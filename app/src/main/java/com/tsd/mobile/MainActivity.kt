package com.tsd.mobile

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.tsd.mobile.databinding.ActivityMainBinding
import com.tsd.mobile.databinding.ItemProductBinding
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.min

data class ProductItem(
    val code: String,
    val name: String,
    val plan: Int,
    var fact: Int = 0
)

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: ProductAdapter
    private lateinit var cameraExecutor: ExecutorService

    private val gson = Gson()
    private val prefs by lazy { getSharedPreferences("tsd_prefs", MODE_PRIVATE) }
    private val textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var toneGenerator: ToneGenerator? = null

    private var products: MutableList<ProductItem> = mutableListOf()
    private var codeIndex: Map<String, List<ProductItem>> = emptyMap()

    private var showOnlyDiffs = false
    private var isFlipped = false

    @Volatile
    private var pausedUntilMs = 0L

    @Volatile
    private var lastRecognizedText = ""

    private val hideBannerRunnable = Runnable {
        binding.tvScanBanner.visibility = View.GONE
    }

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startCamera() else Toast.makeText(this, "Нужен доступ к камере", Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        cameraExecutor = Executors.newSingleThreadExecutor()
        toneGenerator = ToneGenerator(AudioManager.STREAM_MUSIC, 100)

        loadProducts()

        adapter = ProductAdapter(
            onClick = { item ->
                item.fact += 1
                saveAndRefresh()
            },
            onLongClick = { item ->
                showEditFactDialog(item)
            }
        )
        binding.rvProducts.layoutManager = LinearLayoutManager(this)
        binding.rvProducts.adapter = adapter
        refreshList()

        binding.btnPaste1C.setOnClickListener { pasteFrom1C() }
        binding.btnCopyResult.setOnClickListener { copyResultToClipboard() }
        binding.btnFindByName.setOnClickListener { findByNameDialog() }
        binding.btnFilter.setOnClickListener {
            showOnlyDiffs = !showOnlyDiffs
            binding.btnFilter.text = if (showOnlyDiffs) "Расхождения" else "Все"
            refreshList()
        }
        binding.btnFlip.setOnClickListener {
            isFlipped = !isFlipped
            requestedOrientation = if (isFlipped) {
                ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
            } else {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            requestPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacks(hideBannerRunnable)
        cameraExecutor.shutdown()
        textRecognizer.close()
        toneGenerator?.release()
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(binding.previewView.surfaceProvider)
            }
            val analyzer = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .also {
                    it.setAnalyzer(cameraExecutor, ::analyzeImage)
                }

            try {
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analyzer)
            } catch (e: Exception) {
                Toast.makeText(this, "Ошибка камеры: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @OptIn(ExperimentalGetImage::class)
    private fun analyzeImage(imageProxy: ImageProxy) {
        val mediaImage = imageProxy.image
        if (mediaImage == null) {
            imageProxy.close()
            return
        }

        val inputImage = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
        textRecognizer.process(inputImage)
            .addOnSuccessListener { visionText ->
                val rawText = visionText.text
                lastRecognizedText = rawText
                runOnUiThread {
                    binding.tvOcrPreview.text = rawText.replace('\n', ' ').trim()
                }

                val now = System.currentTimeMillis()
                if (now >= pausedUntilMs && rawText.isNotBlank() && codeIndex.isNotEmpty()) {
                    val tokens = rawText.split(TOKEN_SPLIT_REGEX)
                    for (token in tokens) {
                        val norm = normalizeText(token)
                        if (norm.isEmpty()) continue
                        val group = codeIndex[norm]
                        if (group != null) {
                            val matched = group.firstOrNull { it.fact < it.plan } ?: group.last()
                            pausedUntilMs = now + 3000L
                            runOnUiThread { onProductScanned(matched) }
                            break
                        }
                    }
                }
            }
            .addOnCompleteListener {
                imageProxy.close()
            }
    }

    private fun onProductScanned(item: ProductItem) {
        item.fact += 1
        saveAndRefresh()

        val isOverPlan = item.fact > item.plan
        if (isOverPlan) {
            toneGenerator?.startTone(ToneGenerator.TONE_PROP_NACK, 300)
            binding.tvScanBanner.setBackgroundColor(Color.parseColor("#E6C62828"))
            binding.tvScanBanner.text = "⚠ [${item.code}] ${item.name} (Перебор: ${item.fact}/${item.plan})"
        } else {
            toneGenerator?.startTone(ToneGenerator.TONE_PROP_ACK, 150)
            binding.tvScanBanner.setBackgroundColor(Color.parseColor("#E62E7D32"))
            binding.tvScanBanner.text = "✓ [${item.code}] ${item.name} (+1)"
        }

        mainHandler.removeCallbacks(hideBannerRunnable)
        binding.tvScanBanner.visibility = View.VISIBLE
        mainHandler.postDelayed(hideBannerRunnable, 3000L)
    }

    private fun showEditFactDialog(item: ProductItem) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(item.fact.toString())
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle("[${item.code}] ${item.name}")
            .setMessage("План: ${item.plan} | Введите Факт:")
            .setView(input)
            .setPositiveButton("OK") { _, _ ->
                val newValue = input.text.toString().trim().toIntOrNull()
                if (newValue != null && newValue >= 0) {
                    item.fact = newValue
                    saveAndRefresh()
                }
            }
            .setNeutralButton("-1") { _, _ ->
                if (item.fact > 0) {
                    item.fact -= 1
                    saveAndRefresh()
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun findByNameDialog() {
        if (products.isEmpty()) {
            Toast.makeText(this, "Список товаров пуст", Toast.LENGTH_SHORT).show()
            return
        }
        val ocrText = lastRecognizedText
        if (ocrText.isBlank()) {
            toneGenerator?.startTone(ToneGenerator.TONE_PROP_NACK, 250)
            Toast.makeText(this, "Текст с камеры ещё не распознан", Toast.LENGTH_SHORT).show()
            return
        }

        val ocrNorm = normalizeText(ocrText)
        val ocrWords = ocrNorm.split(WORD_SPLIT_REGEX).filter { it.length >= 2 }.toSet()

        val top3 = products.map { item ->
            val nameNorm = normalizeText(item.name)
            val nameWords = nameNorm.split(WORD_SPLIT_REGEX).filter { it.length >= 2 }.toSet()
            val commonWords = ocrWords.intersect(nameWords).size
            val dist = levenshtein(ocrNorm.take(80), nameNorm.take(80))
            Triple(item, commonWords, dist)
        }.sortedWith(
            compareByDescending<Triple<ProductItem, Int, Int>> { it.second }
                .thenBy { it.third }
        ).take(3).map { it.first }

        val labels = top3.map { "[${it.code}] ${it.name} (${it.fact}/${it.plan})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Похожие товары")
            .setItems(labels) { _, which ->
                onProductScanned(top3[which])
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun pasteFrom1C() {
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        val text = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        if (text.isBlank()) {
            Toast.makeText(this, "Буфер обмена пуст", Toast.LENGTH_SHORT).show()
            return
        }

        val parsed = mutableListOf<ProductItem>()
        for (line in text.lines()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val parts = trimmed.split(COLUMN_SPLIT_REGEX)
            if (parts.size >= 3) {
                val code = parts.first().trim()
                val plan = parse1CQuantity(parts.last())
                val name = parts.subList(1, parts.size - 1).joinToString(" ").trim()
                if (code.isNotEmpty() && name.isNotEmpty()) {
                    parsed.add(ProductItem(code = code, name = name, plan = plan, fact = 0))
                }
            }
        }

        if (parsed.isEmpty()) {
            toneGenerator?.startTone(ToneGenerator.TONE_PROP_NACK, 250)
            Toast.makeText(this, "Не удалось распознать строки 1С", Toast.LENGTH_LONG).show()
            return
        }

        products = parsed
        rebuildCodeIndex()
        saveAndRefresh()
        Toast.makeText(this, "Загружено позиций: ${products.size}", Toast.LENGTH_SHORT).show()
    }

    private fun copyResultToClipboard() {
        if (products.isEmpty()) {
            Toast.makeText(this, "Нет данных для копирования", Toast.LENGTH_SHORT).show()
            return
        }
        val sb = StringBuilder("Код\tНоменклатура\tПлан\tФакт\tРазница\n")
        for (p in products) {
            sb.append("${p.code}\t${p.name}\t${p.plan}\t${p.fact}\t${p.fact - p.plan}\n")
        }
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("1C_Inventory", sb.toString()))
        Toast.makeText(this, "Итог скопирован в буфер обмена", Toast.LENGTH_SHORT).show()
    }

    private fun saveAndRefresh() {
        prefs.edit().putString(KEY_PRODUCTS, gson.toJson(products)).apply()
        refreshList()
    }

    private fun loadProducts() {
        val json = prefs.getString(KEY_PRODUCTS, null)
        if (!json.isNullOrEmpty()) {
            val type = object : TypeToken<MutableList<ProductItem>>() {}.type
            products = gson.fromJson(json, type) ?: mutableListOf()
        }
        rebuildCodeIndex()
    }

    private fun rebuildCodeIndex() {
        codeIndex = products.groupBy { normalizeText(it.code) }
    }

    private fun refreshList() {
        val visible = if (showOnlyDiffs) products.filter { it.fact != it.plan } else products
        adapter.submitList(visible)
        val totalPlan = products.sumOf { it.plan }
        val totalFact = products.sumOf { it.fact }
        binding.tvSummary.text = "Позиций: ${products.size} | План: $totalPlan | Факт: $totalFact"
    }

    private fun parse1CQuantity(raw: String): Int {
        val cleaned = raw.trim()
            .replace("\u00A0", "")
            .replace(" ", "")
            .replace(',', '.')
        return cleaned.toDoubleOrNull()?.toInt() ?: 0
    }

    private fun normalizeText(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input.trim().uppercase()) {
            sb.append(HOMOGLYPHS[ch] ?: ch)
        }
        return sb.toString()
    }

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[b.length]
    }

    private class ProductAdapter(
        private val onClick: (ProductItem) -> Unit,
        private val onLongClick: (ProductItem) -> Unit
    ) : RecyclerView.Adapter<ProductAdapter.VH>() {

        private var items: List<ProductItem> = emptyList()

        fun submitList(newItems: List<ProductItem>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val binding = ItemProductBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return VH(binding)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.binding.tvTitle.text = "[${item.code}] ${item.name}"
            val diff = item.fact - item.plan
            holder.binding.tvCounts.text = "План: ${item.plan}  |  Факт: ${item.fact}  |  Разница: $diff"

            val bgColor = when {
                item.fact == item.plan -> Color.parseColor("#C8E6C9")
                item.fact > item.plan -> Color.parseColor("#FFCDD2")
                item.fact > 0 -> Color.parseColor("#FFF9C4")
                else -> Color.WHITE
            }
            holder.binding.itemRoot.setBackgroundColor(bgColor)

            holder.itemView.setOnClickListener { onClick(item) }
            holder.itemView.setOnLongClickListener {
                onLongClick(item)
                true
            }
        }

        override fun getItemCount(): Int = items.size

        class VH(val binding: ItemProductBinding) : RecyclerView.ViewHolder(binding.root)
    }

    companion object {
        private const val KEY_PRODUCTS = "products_json"
        private val TOKEN_SPLIT_REGEX = Regex("[\\s()\\[\\]{},;:\"'<>]+")
        private val WORD_SPLIT_REGEX = Regex("[\\s()\\[\\]{},.;:/\\\\-]+")
        private val COLUMN_SPLIT_REGEX = Regex("\\t|\\s{2,}")

        private val HOMOGLYPHS = mapOf(
            'А' to 'A',
            'В' to 'B',
            'Е' to 'E',
            'Ё' to 'E',
            'К' to 'K',
            'М' to 'M',
            'Н' to 'H',
            'О' to 'O',
            'Р' to 'P',
            'С' to 'C',
            'Т' to 'T',
            'Х' to 'X'
        )
    }
}
