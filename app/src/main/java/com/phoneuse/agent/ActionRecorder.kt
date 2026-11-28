package com.phoneuse.agent

import android.content.Context
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.io.File

data class RecordedStep(
    val action: String,
    val packageName: String,
    val text: String = "",
    val viewId: String = "",
    val x: Int = -1,
    val y: Int = -1,
)

object ActionRecorder {
    private const val FILE_NAME = "recorded_workflows.json"
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    private val _stepCount = MutableStateFlow(0)
    val stepCount: StateFlow<Int> = _stepCount.asStateFlow()

    private val lock = Any()
    private val currentSteps = mutableListOf<RecordedStep>()
    private var storageFile: File? = null
    private var ownPackage: String = ""
    private var lastPackage: String = ""
    private var lastScrollTimeMs: Long = 0L

    fun init(context: Context) {
        val appCtx = context.applicationContext
        if (storageFile == null) {
            storageFile = File(appCtx.filesDir, FILE_NAME)
        }
        if (ownPackage.isEmpty()) {
            ownPackage = appCtx.packageName
        }
    }

    fun startRecording(context: Context) {
        init(context)
        synchronized(lock) {
            currentSteps.clear()
            lastPackage = ""
            lastScrollTimeMs = 0L
            _stepCount.value = 0
            _isRecording.value = true
        }
    }

    fun cancelRecording() {
        synchronized(lock) {
            _isRecording.value = false
            currentSteps.clear()
            _stepCount.value = 0
        }
    }

    fun stopAndSave(context: Context, name: String): Int {
        init(context)
        val cleanName = name.trim().ifEmpty { "Workflow ${System.currentTimeMillis() % 10000}" }
        val snapshot: List<RecordedStep>
        synchronized(lock) {
            _isRecording.value = false
            snapshot = currentSteps.toList()
            currentSteps.clear()
            _stepCount.value = 0
        }
        if (snapshot.isEmpty()) return 0

        val all = loadAll().toMutableMap()
        all[cleanName] = snapshot
        saveAll(all)
        return snapshot.size
    }

    fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!_isRecording.value || event == null) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg.isEmpty() || pkg == ownPackage || pkg == "com.android.systemui") return

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                synchronized(lock) {
                    if (pkg != lastPackage) {
                        lastPackage = pkg
                        addStepLocked(RecordedStep(action = "OPEN_APP", packageName = pkg))
                    }
                }
            }

            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                val source = event.source
                val rect = Rect()
                var cx = -1
                var cy = -1
                var viewId = ""
                var label = event.text?.joinToString(" ")?.trim().orEmpty()
                if (label.isEmpty()) {
                    label = event.contentDescription?.toString()?.trim().orEmpty()
                }
                if (source != null) {
                    source.getBoundsInScreen(rect)
                    if (!rect.isEmpty) {
                        cx = rect.centerX()
                        cy = rect.centerY()
                    }
                    viewId = source.viewIdResourceName.orEmpty()
                    if (label.isEmpty()) {
                        label = source.text?.toString()?.trim()
                            ?: source.contentDescription?.toString()?.trim()
                            ?: ""
                    }
                }
                synchronized(lock) {
                    addStepLocked(
                        RecordedStep(
                            action = "CLICK",
                            packageName = pkg,
                            text = label.take(80),
                            viewId = viewId.substringAfterLast('/'),
                            x = cx,
                            y = cy,
                        ),
                    )
                }
            }

            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                val typed = event.text?.joinToString("")?.trim().orEmpty()
                if (typed.isEmpty()) return
                val viewId = event.source?.viewIdResourceName?.substringAfterLast('/').orEmpty()
                synchronized(lock) {
                    val last = currentSteps.lastOrNull()
                    if (last != null && last.action == "TYPE_TEXT" && last.packageName == pkg && last.viewId == viewId) {
                        currentSteps[currentSteps.lastIndex] = last.copy(text = typed.take(120))
                    } else {
                        addStepLocked(
                            RecordedStep(
                                action = "TYPE_TEXT",
                                packageName = pkg,
                                text = typed.take(120),
                                viewId = viewId,
                            ),
                        )
                    }
                }
            }

            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                val now = System.currentTimeMillis()
                synchronized(lock) {
                    if (now - lastScrollTimeMs > 1000L) {
                        lastScrollTimeMs = now
                        addStepLocked(RecordedStep(action = "SCROLL", packageName = pkg))
                    }
                }
            }
        }
    }

    private fun addStepLocked(step: RecordedStep) {
        currentSteps.add(step)
        _stepCount.value = currentSteps.size
    }

    fun listWorkflows(): List<String> {
        return loadAll().entries.map { (name, steps) -> "$name (${steps.size} langkah)" }
    }

    fun getWorkflow(name: String): String? {
        val all = loadAll()
        val matched = all.entries.firstOrNull { it.key.equals(name.trim(), ignoreCase = true) }
            ?: all.entries.firstOrNull { it.key.contains(name.trim(), ignoreCase = true) }
            ?: return null

        val sb = StringBuilder()
        sb.appendLine("Workflow: ${matched.key}")
        sb.appendLine("Ikuti urutan langkah berikut secara berurutan:")
        matched.value.forEachIndexed { idx, s ->
            val num = idx + 1
            val detail = when (s.action) {
                "OPEN_APP" -> "Buka aplikasi ${s.packageName}"
                "CLICK" -> buildString {
                    append("Klik")
                    if (s.text.isNotEmpty()) append(" \"${s.text}\"")
                    if (s.viewId.isNotEmpty()) append(" [id: ${s.viewId}]")
                    if (s.x >= 0 && s.y >= 0) append(" di koordinat (${s.x}, ${s.y})")
                    append(" pada ${s.packageName}")
                }
                "TYPE_TEXT" -> "Ketik teks \"${s.text}\" pada ${s.packageName}" +
                    if (s.viewId.isNotEmpty()) " [id: ${s.viewId}]" else ""
                "SCROLL" -> "Scroll layar pada ${s.packageName}"
                else -> "${s.action} pada ${s.packageName}"
            }
            sb.appendLine("$num. $detail")
        }
        return sb.toString().trim()
    }

    fun deleteWorkflow(name: String): Boolean {
        val all = loadAll().toMutableMap()
        val key = all.keys.firstOrNull { it.equals(name.trim(), ignoreCase = true) } ?: return false
        all.remove(key)
        saveAll(all)
        return true
    }

    private fun loadAll(): Map<String, List<RecordedStep>> {
        val file = storageFile ?: return emptyMap()
        if (!file.exists()) return emptyMap()
        return runCatching {
            val root = json.parseToJsonElement(file.readText()) as? JsonObject ?: return emptyMap()
            val result = linkedMapOf<String, List<RecordedStep>>()
            for ((name, value) in root) {
                val arr = value as? JsonArray ?: continue
                val steps = arr.mapNotNull { el ->
                    val obj = el as? JsonObject ?: return@mapNotNull null
                    RecordedStep(
                        action = (obj["action"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null,
                        packageName = (obj["packageName"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                        text = (obj["text"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                        viewId = (obj["viewId"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                        x = (obj["x"] as? JsonPrimitive)?.intOrNull ?: -1,
                        y = (obj["y"] as? JsonPrimitive)?.intOrNull ?: -1,
                    )
                }
                result[name] = steps
            }
            result
        }.getOrDefault(emptyMap())
    }

    private fun saveAll(data: Map<String, List<RecordedStep>>) {
        val file = storageFile ?: return
        val root = buildJsonObject {
            for ((name, steps) in data) {
                put(
                    name,
                    buildJsonArray {
                        for (s in steps) {
                            add(
                                buildJsonObject {
                                    put("action", s.action)
                                    put("packageName", s.packageName)
                                    put("text", s.text)
                                    put("viewId", s.viewId)
                                    put("x", s.x)
                                    put("y", s.y)
                                },
                            )
                        }
                    },
                )
            }
        }
        runCatching { file.writeText(root.toString()) }
    }
}
