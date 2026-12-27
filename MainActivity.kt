package com.bestiati.app

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.app.*
import android.media.RingtoneManager
import android.content.*
import android.content.pm.ServiceInfo
import android.graphics.*
import android.net.Uri
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.*
import android.provider.Settings
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import android.view.*
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.activity.ComponentActivity
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.key
import io.github.sceneview.SceneView
import io.github.sceneview.node.ModelNode
import io.github.sceneview.rememberEngine
import io.github.sceneview.rememberModelInstance
import io.github.sceneview.rememberModelLoader
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeUnit.HOURS
import kotlin.math.abs

data class ChatMsg(val text: String, val isUser: Boolean, val image: Bitmap? = null)

object GigiState {
    var isSpeaking: Boolean by mutableStateOf(false)
}

private fun secureGigiPreferences(context: Context): android.content.SharedPreferences {
    val masterKey = androidx.security.crypto.MasterKey.Builder(context)
        .setKeyScheme(androidx.security.crypto.MasterKey.KeyScheme.AES256_GCM).build()
    val secure = androidx.security.crypto.EncryptedSharedPreferences.create(
        context, "gigi_secure_prefs", masterKey,
        androidx.security.crypto.EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        androidx.security.crypto.EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )
    val legacy = context.getSharedPreferences("gigi_prefs", Context.MODE_PRIVATE)
    if (!secure.getBoolean("legacy_migrated", false)) {
        listOf("api_key", "meshy_key", "meshy_last_task_id", "gh_repo").forEach { key ->
            if (!secure.contains(key) && legacy.contains(key)) secure.edit().putString(key, legacy.getString(key, "")).apply()
        }
        secure.edit().putBoolean("legacy_migrated", true).apply()
        legacy.edit().clear().apply()
    }
    return secure
}

private fun loadGigiHistory(prefs: android.content.SharedPreferences): List<ChatMsg> {
    return runCatching {
        val raw = prefs.getString("gigi_chat_history_v1", "[]").orEmpty()
        val array = JSONArray(raw)
        buildList {
            val start = (array.length() - 150).coerceAtLeast(0)
            for (i in start until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val text = item.optString("text")
                if (text.isNotBlank()) add(ChatMsg(text, item.optBoolean("isUser", false)))
            }
        }
    }.getOrDefault(emptyList())
}

private fun saveGigiHistory(prefs: android.content.SharedPreferences, messages: List<ChatMsg>) {
    val array = JSONArray()
    messages.takeLast(150).forEach { message ->
        // Store text only; image attachments are not retained in chat history.
        array.put(JSONObject().put("text", message.text).put("isUser", message.isUser))
    }
    prefs.edit().putString("gigi_chat_history_v1", array.toString()).apply()
}

private fun createWifiOnlyHttpClient(
    context: Context,
    connectTimeoutSeconds: Long = 25,
    readTimeoutSeconds: Long = 90,
    callTimeoutSeconds: Long = 110
): OkHttpClient? {
    val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    val wifiNetwork = manager.allNetworks.firstOrNull { network ->
        val caps = manager.getNetworkCapabilities(network)
        caps != null &&
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    } ?: return null

    return OkHttpClient.Builder()
        .socketFactory(wifiNetwork.socketFactory)
        .dns { hostname -> wifiNetwork.getAllByName(hostname).toList() }
        .connectTimeout(connectTimeoutSeconds, TimeUnit.SECONDS)
        .readTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
        .callTimeout(callTimeoutSeconds, TimeUnit.SECONDS)
        .build()
}

private const val GIGI_DAILY_CHANNEL = "gigi_daily_discovery"
private const val GIGI_DAILY_WORK = "gigi_daily_free_site_discovery"

private fun createGigiNotificationChannel(context: Context) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            GIGI_DAILY_CHANNEL, "تنبيهات جيجي اليومية", NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "تنبيه محمود بنتائج البحث اليومي واقتراحات تطوير جيجي"
            enableVibration(true)
            setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION), null)
        }
        manager.createNotificationChannel(channel)
    }
}

private fun showGigiDailyNotification(context: Context, message: String) {
    createGigiNotificationChannel(context)
    val openApp = PendingIntent.getActivity(
        context, 7102,
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )
    val notification = NotificationCompat.Builder(context, GIGI_DAILY_CHANNEL)
        .setSmallIcon(android.R.drawable.ic_dialog_info)
        .setContentTitle("جيجي تنادي محمود")
        .setContentText(message.take(180))
        .setStyle(NotificationCompat.BigTextStyle().bigText(message))
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setCategory(NotificationCompat.CATEGORY_REMINDER)
        .setAutoCancel(true)
        .setContentIntent(openApp)
        .addAction(android.R.drawable.ic_menu_view, "افتح جيجي", openApp)
        .build()
    runCatching { NotificationManagerCompat.from(context).notify(7102, notification) }
}

private fun scheduleGigiDailyDiscovery(context: Context, enabled: Boolean) {
    val work = WorkManager.getInstance(context)
    if (!enabled) {
        work.cancelUniqueWork(GIGI_DAILY_WORK)
        return
    }
    val constraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.UNMETERED)
        .build()
    val request = PeriodicWorkRequestBuilder<GigiDailyDiscoveryWorker>(24, HOURS)
        .setConstraints(constraints)
        .build()
    work.enqueueUniquePeriodicWork(GIGI_DAILY_WORK, ExistingPeriodicWorkPolicy.UPDATE, request)
}

class GigiDailyDiscoveryWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val connectivity = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val active = connectivity.activeNetwork
        val caps = active?.let { connectivity.getNetworkCapabilities(it) }
        val isValidatedWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        if (!isValidatedWifi) return@withContext Result.retry()
        val prefs = runCatching { secureGigiPreferences(applicationContext) }.getOrNull() ?: return@withContext Result.retry()
        val key = prefs.getString("api_key", "").orEmpty()
        if (key.isBlank()) {
            showGigiDailyNotification(applicationContext, "محمود، أضف مفتاح Gemini في إعدادات جيجي حتى نبدأ البحث اليومي عن خدمات 3D المجانية.")
            return@withContext Result.success()
        }
        val prompt = "ابحث اليوم عبر الإنترنت عن خدمات الذكاء الاصطناعي المجانية أو ذات الحصة اليومية المجانية التي تفيد جيجي: إنشاء وتعديل الصور (بما فيها Nano Banana)، فهم الصور، المحادثة والبحث، وإنشاء وتحريك وتعديل شخصيات 3D من الصور وتبديل الملابس والشعر والوجه مع دعم GLB/FBX. افحص توفرها في تونس، هل تقبل تسجيل Google، حدود الخطة المجانية اليومية، وهل توفر API أم موقعاً يتطلب استعمالاً يدوياً. اذكر ChatGPT Free كخدمة يمكن لمحمود فتحها يدوياً ولا تدّعِ أن التطبيق يستطيع استعمال حصتها آلياً. لا تتجاوز CAPTCHA أو شروط المواقع ولا تفترض أن الخدمة مجانية بلا حدود. أعطني أفضل 5 فرص وتغييرات اليوم، الروابط الرسمية، وخطوات آمنة ليوافق محمود قبل أي تجربة أو تسجيل أو رفع صورة."
        val report = askGeminiWithGoogleSearch(applicationContext, key, prompt)
        val folder = File(applicationContext.filesDir, "gigi_memory/daily_discovery")
        folder.mkdirs()
        val stamp = java.text.SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.US).format(java.util.Date())
        File(folder, "$stamp.txt").writeText(report, Charsets.UTF_8)
        val summary = report.lineSequence().filter { it.isNotBlank() }.take(3).joinToString(" ").ifBlank { "حضّرت تقرير البحث اليومي عن مواقع إنشاء وتطوير المجسمات ثلاثية الأبعاد." }
        showGigiDailyNotification(applicationContext, "محمود، كملت البحث اليومي. $summary شنوة تحب نعمل اليوم؟ افتح جيجي لقراءة التقرير واختيار ما تريد تجربته.")
        Result.success()
    }
}

class MainActivity : ComponentActivity() {
    private var tts: TextToSpeech? = null

    private fun installDefaultGigiAvatar() {
        // Keep the bundled reference portrait separate from the user's editable avatar.
        // This lets app updates add the new GIGI image without overwriting a custom avatar.
        listOf("gigi_reference.png", "gigi_reference_thumb.png").forEach { assetName ->
            val referenceFile = File(filesDir, assetName)
            if (!referenceFile.exists()) {
                runCatching {
                    assets.open(assetName).use { input ->
                        FileOutputStream(referenceFile).use { output -> input.copyTo(output) }
                    }
                }
            }
        }
        val target = File(filesDir, "gigi_avatar.png")
        if (!target.exists()) {
            runCatching {
                assets.open("gigi_avatar.png").use { input ->
                    FileOutputStream(target).use { output -> input.copyTo(output) }
                }
            }
        }
        val thumb = File(filesDir, "gigi_avatar_thumb.png")
        if (!thumb.exists()) {
            runCatching {
                val existingAvatar = BitmapFactory.decodeFile(target.absolutePath)
                if (existingAvatar != null) {
                    val side = minOf(existingAvatar.width, existingAvatar.height)
                    val left = ((existingAvatar.width - side) / 2).coerceAtLeast(0)
                    val top = if (existingAvatar.height > existingAvatar.width) 0 else ((existingAvatar.height - side) / 2).coerceAtLeast(0)
                    val square = Bitmap.createBitmap(existingAvatar, left, top, side, side)
                    FileOutputStream(thumb).use { output -> square.compress(Bitmap.CompressFormat.PNG, 100, output) }
                    square.recycle()
                    existingAvatar.recycle()
                } else {
                    assets.open("gigi_avatar_thumb.png").use { input ->
                        FileOutputStream(thumb).use { output -> input.copyTo(output) }
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installDefaultGigiAvatar()
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale("ar")
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) { GigiState.isSpeaking = true }
                    override fun onDone(utteranceId: String?) { GigiState.isSpeaking = false }
                    @Deprecated("Deprecated")
                    override fun onError(utteranceId: String?) { GigiState.isSpeaking = false }
                })
            }
        }
        setContent {
            GigiAppScreen(onSpeak = { text ->
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), "gigi_utterance")
            })
        }
    }

    override fun onDestroy() {
        GigiState.isSpeaking = false
        tts?.shutdown()
        super.onDestroy()
    }
}
fun removeWhiteBackground(src: Bitmap): Bitmap {
    // Remove only a flat background connected to the image edges. This supports
    // both white studio backgrounds and uniform black backgrounds without
    // deleting similarly coloured details inside the character.
    if (src.width < 3 || src.height < 3) return src
    val out = src.copy(Bitmap.Config.ARGB_8888, true)
    val w = out.width
    val h = out.height
    val pixels = IntArray(w * h)
    out.getPixels(pixels, 0, w, 0, 0, w, h)
    val corners = intArrayOf(pixels[0], pixels[w - 1], pixels[(h - 1) * w], pixels[h * w - 1])
    fun close(a: Int, b: Int, tolerance: Int): Boolean =
        abs(android.graphics.Color.red(a) - android.graphics.Color.red(b)) <= tolerance &&
        abs(android.graphics.Color.green(a) - android.graphics.Color.green(b)) <= tolerance &&
        abs(android.graphics.Color.blue(a) - android.graphics.Color.blue(b)) <= tolerance
    val candidate = corners.firstOrNull { c -> corners.count { close(c, it, 38) } >= 3 } ?: return out
    val bgR = android.graphics.Color.red(candidate)
    val bgG = android.graphics.Color.green(candidate)
    val bgB = android.graphics.Color.blue(candidate)
    fun isBackground(c: Int): Boolean =
        abs(android.graphics.Color.red(c) - bgR) <= 44 &&
        abs(android.graphics.Color.green(c) - bgG) <= 44 &&
        abs(android.graphics.Color.blue(c) - bgB) <= 44
    val visited = BooleanArray(pixels.size)
    val queue = java.util.ArrayDeque<Int>()
    fun add(index: Int) {
        if (index in pixels.indices && !visited[index] && isBackground(pixels[index])) {
            visited[index] = true
            queue.addLast(index)
        }
    }
    for (x in 0 until w) { add(x); add((h - 1) * w + x) }
    for (y in 0 until h) { add(y * w); add(y * w + w - 1) }
    while (queue.isNotEmpty()) {
        val i = queue.removeFirst()
        pixels[i] = android.graphics.Color.TRANSPARENT
        val x = i % w
        val y = i / w
        if (x > 0) add(i - 1)
        if (x < w - 1) add(i + 1)
        if (y > 0) add(i - w)
        if (y < h - 1) add(i + w)
    }
    out.setPixels(pixels, 0, w, 0, 0, w, h)
    return out
}

private fun decodeGigiImage(context: Context, uri: Uri, maxSide: Int = 1600): Bitmap? {
    return runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxSide) sample *= 2
        val options = BitmapFactory.Options().apply {
            inJustDecodeBounds = false
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
    }.getOrNull()
}

@Composable
fun GigiAppScreen(onSpeak: (String) -> Unit) {
    val context = LocalContext.current
    val prefs = remember { secureGigiPreferences(context) }
    var apiKey by remember { mutableStateOf(prefs.getString("api_key", "") ?: "") }
    var meshyKey by remember { mutableStateOf(prefs.getString("meshy_key", "") ?: "") }
    val storedRepo = prefs.getString("gh_repo", "").orEmpty()
    var ghRepo by remember {
        mutableStateOf(
            storedRepo.takeIf {
                it.substringAfter("/", "").isNotBlank() && it != "mahmoudbessais777-lab/-"
            } ?: "mahmoudbessais777-lab/GIGI-AI"
        )
    }
    var dailyDiscovery by remember { mutableStateOf(prefs.getBoolean("daily_discovery", true)) }
    // Keep the home screen visible on first launch; missing API keys are explained in a small banner.
    var showSettings by remember { mutableStateOf(false) }
    var inputText by remember { mutableStateOf("") }
    var isLoading by remember { mutableStateOf(false) }
    var avatarTick by remember { mutableStateOf(0) }
    var isFloating by remember { mutableStateOf(false) }
    var pendingImage by remember { mutableStateOf<Bitmap?>(null) }
    var showMultiAi by remember { mutableStateOf(false) }
    var modelReloadKey by remember { mutableIntStateOf(0) }
    val hasGlb = remember(modelReloadKey) { File(context.filesDir, "gigi_character.glb").exists() }

    val messages = remember {
        mutableStateListOf<ChatMsg>().apply {
            addAll(loadGigiHistory(prefs).ifEmpty {
                listOf(ChatMsg("أهلاً محمود! أنا جيجي GIGI AI. أزرار Google وYouTube وMulti-AI موجودة فوق المحادثة. أرفق صورة لتحليلها، أو اكتب: بحث: لسؤال يحتاج الإنترنت، أو مجسم: بعد إرفاق صورة لإنشاء GLB عبر خدمة 3D ومفتاحها. اسمي جيجي دائماً، وGemini وبقية الخدمات محركات أستعين بها.", false))
            })
        }
    }
    fun addMessage(message: ChatMsg) {
        messages.add(message)
        while (messages.size > 150) messages.removeAt(0)
        saveGigiHistory(prefs, messages)
    }
    val avatarBitmap = remember(avatarTick) {
        val file = File(context.filesDir, "gigi_avatar_thumb.png")
        if (file.exists()) BitmapFactory.decodeFile(file.absolutePath) else null
    }
    val referenceAvatarBitmap = remember {
        File(context.filesDir, "gigi_reference.png").let { file ->
            if (file.exists()) BitmapFactory.decodeFile(file.absolutePath) else null
        }
    }

    fun applyAvatarBitmap(rawBmp: Bitmap) {
        val cleanBmp = removeWhiteBackground(rawBmp)
        FileOutputStream(File(context.filesDir, "gigi_avatar.png")).use { out ->
            cleanBmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        val side = minOf(cleanBmp.width, cleanBmp.height)
        val left = ((cleanBmp.width - side) / 2).coerceAtLeast(0)
        val top = if (cleanBmp.height > cleanBmp.width) 0 else ((cleanBmp.height - side) / 2).coerceAtLeast(0)
        val thumb = Bitmap.createBitmap(cleanBmp, left, top, side, side)
        FileOutputStream(File(context.filesDir, "gigi_avatar_thumb.png")).use { out ->
            thumb.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        if (thumb !== cleanBmp) thumb.recycle()
        avatarTick++
        if (isFloating) {
            context.stopService(Intent(context, FloatingGigiService::class.java))
            val svc = Intent(context, FloatingGigiService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(svc)
            else context.startService(svc)
        }
    }

    val avatarPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let {
            decodeGigiImage(context, it, maxSide = 2048)?.let(::applyAvatarBitmap)
        }
    }

    val chatImagePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let { selectedUri ->
            runCatching { decodeGigiImage(context, selectedUri, maxSide = 1600) }.onSuccess { decoded ->
                if (decoded != null) {
                    pendingImage = decoded
                } else {
                    addMessage(ChatMsg("محمود، ما نجمتش نقرأ ملف الصورة. جرّب صورة JPG أو PNG أخرى.", false))
                }
            }.onFailure {
                addMessage(ChatMsg("محمود، صار خطأ أثناء فتح الصورة: ${it.localizedMessage ?: "ملف غير مدعوم"}.", false))
            }
        }
    }

    val scope = rememberCoroutineScope()
    fun sendPrompt(prompt: String) {
        if ((prompt.isNotEmpty() || pendingImage != null) && !isLoading) {
            val attachedImg = pendingImage
            pendingImage = null
            addMessage(ChatMsg(if (prompt.isEmpty()) "تحليل الصورة المرفقة" else prompt, true, attachedImg))
            isLoading = true
            scope.launch {
                val key = apiKey.trim()
                val normalizedPrompt = prompt.lowercase(Locale.ROOT)
                    .replace("ـ", "")
                    .replace("أ", "ا").replace("إ", "ا").replace("آ", "ا")
                if (normalizedPrompt.contains("banana ai") || normalizedPrompt.contains("banane ai") || normalizedPrompt.contains("بانانا اي") || normalizedPrompt.contains("بانانا ايه")) {
                    openExternalAiSite(context, "https://www.getbanana.ai/")
                    val result = "محمود، فتحتلك Banana AI. هذا موقع لإنشاء الصور بالذكاء الاصطناعي: سجّل الدخول من الموقع بنفسك، وبعدها ارفع الصورة واكتب وصف التعديل. إذا كنت تقصد Nano Banana من Google، افتح Gemini من الزر الموجود فوق. ما نفسّرش كلمة Banana كموزة كي تجي مع AI 😊."
                    addMessage(ChatMsg(result, false))
                    onSpeak(result)
                } else if (normalizedPrompt.contains("nano banana") || normalizedPrompt.contains("نانو بانانا")) {
                    openExternalAiSite(context, "https://gemini.google.com/")
                    val result = "محمود، فتحتلك Gemini لاستعمال Nano Banana حسب توفره في حسابك وحدود الاستخدام. ابعث الصورة واكتب التعديل اللي تحبه."
                    addMessage(ChatMsg(result, false))
                    onSpeak(result)
                } else if (normalizedPrompt == "google" || normalizedPrompt.contains("افتح جوجل") || normalizedPrompt.contains("open google")) {
                    openExternalAiSite(context, "https://www.google.com/")
                    val result = "فتحتلك Google. تنجم تبحث مباشرة من المتصفح وترجع لجيجي وقت تحب."
                    addMessage(ChatMsg(result, false)); onSpeak(result)
                } else if (normalizedPrompt == "youtube" || normalizedPrompt.contains("افتح يوتيوب") || normalizedPrompt.contains("open youtube")) {
                    openExternalAiSite(context, "https://www.youtube.com/")
                    val result = "فتحتلك YouTube. تنجم تشاهد الفيديوهات وترجع للمحادثة وقت تحب."
                    addMessage(ChatMsg(result, false)); onSpeak(result)
                } else if (prompt.startsWith("لباس:") || prompt.startsWith("ملابس:") || prompt.startsWith("غيّر ملابس")) {
                    val outfit = prompt.substringAfter(":", prompt).trim()
                    val result = withContext(Dispatchers.IO) { changeGigiClothes(context, meshyKey.trim(), outfit) }
                    addMessage(ChatMsg(result, false))
                    if (result.contains("تم إنشاء نسخة جديدة")) modelReloadKey++
                    onSpeak(result)
                } else if ((normalizedPrompt.contains("مجسم") || normalizedPrompt.contains("3d") || normalizedPrompt.contains("ثلاثي الابعاد")) && attachedImg != null) {
                    val desc = prompt.substringAfter(":", prompt).trim()
                    val result = withContext(Dispatchers.IO) { generateGlbFromImage(context, meshyKey.trim(), attachedImg, desc) }
                    addMessage(ChatMsg(result, false))
                    if (result.contains("نجح إنشاء مجسم")) modelReloadKey++
                    onSpeak(result)
                } else if (prompt.startsWith("بحث:") || prompt.startsWith("ابحث") || prompt.startsWith("فتّش")) {
                    val query = prompt.removePrefix("بحث:").trim()
                    val reply = withContext(Dispatchers.IO) { askGeminiWithGoogleSearch(context, key, query) }
                    addMessage(ChatMsg(reply, false))
                    onSpeak(reply)
                } else if (normalizedPrompt.contains("مجسم") || normalizedPrompt.contains("3d") || normalizedPrompt.contains("ثلاثي الابعاد") || prompt.startsWith("صورة:")) {
                    addMessage(ChatMsg("باش ننشئ مجسماً 3D، اضغط زر الصورة وأرفق صورة واضحة للشخصية، ثم اكتب: مجسم: حوّل الصورة إلى شخصية كاملة بصيغة GLB. يلزم مفتاح Meshy API ورصيد متاح؛ Gemini وحده يحلل الصورة ولا ينشئ ملف GLB.", false))
                } else if (prompt.startsWith("طور:") || prompt.startsWith("عدل:")) {
                    val reply = "نجم نحلّل طلب التطوير ونحضّر تعديلات في المصدر، لكن التطبيق لا يبدّل كوده أو ينشره وحده. التحديثات تتطلب مراجعة وبناء GitHub قبل تثبيتها."
                    addMessage(ChatMsg(reply, false))
                    onSpeak(reply)
                } else {
                    val visionPrompt = if (attachedImg != null) {
                        "أنتِ جيجي. توجد صورة مرفقة فعلياً في نفس الطلب. حلّلي محتواها بصرياً الآن: اذكري ما يظهر بوضوح، وصف الشخصية والملابس والوضعية والخلفية، ولا تقولي إنك لا تستطيعين رؤية الصور. إذا لم تصلك بيانات الصورة تقنياً فقولي إن مرفق الصورة لم يصل، ولا تختلقي وصفاً. طلب محمود: $prompt"
                    } else prompt
                    val reply = withContext(Dispatchers.IO) {
                        askGeminiSmart(context, key, visionPrompt.ifEmpty { "أنا جيجي. حلّلي الصورة المرفقة بصرياً بالتفصيل، وصفي العناصر الظاهرة دون تخمين." }, attachedImg)
                    }
                    addMessage(ChatMsg(reply, false))
                    onSpeak(reply)
                }
                isLoading = false
            }
        }
    }

    val voiceLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val spoken = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (!spoken.isNullOrBlank()) sendPrompt(spoken)
        }
    }
    val notificationPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) showGigiDailyNotification(context, "محمود، جيجي جاهزة للتنبيه اليومي. سأترك لك تقريراً مكتوباً للمراجعة.")
    }
    val micPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-TN")
                putExtra(RecognizerIntent.EXTRA_PROMPT, "تحدث الآن مع GIGI...")
            }
            try { voiceLauncher.launch(intent) } catch (_: Exception) {}
        }
    }

    LaunchedEffect(Unit) {
        if (!prefs.contains("daily_discovery")) {
            prefs.edit().putBoolean("daily_discovery", true).apply()
        }
        if (prefs.getBoolean("daily_discovery", true)) scheduleGigiDailyDiscovery(context, true)
        createGigiNotificationChannel(context)
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(Color(0xFF0D1117), Color(0xFF161B22))))
    ) {
        Column(modifier = Modifier.fillMaxSize().padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(50.dp)
                            .clip(CircleShape)
                            .background(Brush.linearGradient(listOf(Color(0xFF7F5AF0), Color(0xFF2CB67D))))
                            .border(2.dp, Color(0xFF7F5AF0), CircleShape)
                            .clickable { avatarPicker.launch("image/*") },
                        contentAlignment = Alignment.Center
                    ) {
                        if (avatarBitmap != null) {
                            Image(
                                bitmap = avatarBitmap.asImageBitmap(),
                                contentDescription = "GIGI",
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            Text("GIGI", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    Column {
                        Text("GIGI AI", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.ExtraBold)
                        Text("Google • YouTube • Multi-AI • 3D • v1.11", color = Color(0xFF94A1B2), fontSize = 10.sp)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Button(
                        onClick = {
                            if (isFloating) {
                                context.stopService(Intent(context, FloatingGigiService::class.java))
                                isFloating = false
                            } else if (!Settings.canDrawOverlays(context)) {
                                context.startActivity(Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:${context.packageName}")
                                ))
                            } else {
                                val svc = Intent(context, FloatingGigiService::class.java)
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(svc)
                                else context.startService(svc)
                                isFloating = true
                            }
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isFloating) Color(0xFFE53170) else Color(0xFF7F5AF0)
                        ),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(if (isFloating) "إيقاف جيجي" else "جيجي العائمة", fontSize = 12.sp, color = Color.White)
                    }

                    OutlinedButton(
                        onClick = { showSettings = !showSettings },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text("الإعدادات", fontSize = 12.sp, color = Color.White)
                    }
                }
            }

            Spacer(Modifier.height(6.dp))
            // Always-visible quick access bar: keep it outside the chat list and settings branches.
            Text("الوصول السريع — Google • YouTube • Multi-AI", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = { openExternalAiSite(context, "https://www.google.com/") },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF3157B7)),
                    contentPadding = PaddingValues(horizontal = 2.dp, vertical = 9.dp)
                ) { Text("Google", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                Button(
                    onClick = { openExternalAiSite(context, "https://www.youtube.com/") },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD92736)),
                    contentPadding = PaddingValues(horizontal = 2.dp, vertical = 9.dp)
                ) { Text("YouTube", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                Button(
                    onClick = { showMultiAi = true },
                    modifier = Modifier.weight(1.15f),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF7F5AF0)),
                    contentPadding = PaddingValues(horizontal = 2.dp, vertical = 9.dp)
                ) { Text("Multi-AI", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold) }
            }
            if (!hasGlb && referenceAvatarBitmap != null) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF171D27)),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth().height(158.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Image(
                            bitmap = referenceAvatarBitmap.asImageBitmap(),
                            contentDescription = "GIGI full-body transparent reference avatar",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxHeight().width(94.dp)
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
                            Text("هذه جيجي — صورتها المرجعية", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                            Text("صورة كاملة بخلفية شفافة. عند إنشاء ملف GLB حقيقي سيظهر المجسم المتحرك هنا.", color = Color(0xFFB8C4D6), fontSize = 11.sp)
                        }
                    }
                }
            }
            if (apiKey.isBlank()) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF252B36)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("أضف مفتاح Gemini مرة واحدة لتفعيل المحادثة ورؤية الصور والبحث من داخل جيجي.", color = Color.White, fontSize = 11.sp, modifier = Modifier.weight(1f))
                        TextButton(onClick = { showSettings = true }) { Text("إعدادات", color = Color(0xFF2CB67D)) }
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                AssistChip(onClick = { openExternalAiSite(context, "https://gemini.google.com/") }, label = { Text("Gemini") })
                AssistChip(onClick = { openExternalAiSite(context, "https://chatgpt.com/") }, label = { Text("ChatGPT") })
                AssistChip(onClick = { openExternalAiSite(context, "https://www.getbanana.ai/") }, label = { Text("Banana AI") })
                AssistChip(onClick = { openExternalAiSite(context, "https://www.perplexity.ai/") }, label = { Text("Perplexity") })
                AssistChip(onClick = { openExternalAiSite(context, "https://claude.ai/") }, label = { Text("Claude") })
                AssistChip(onClick = { openExternalAiSite(context, "https://copilot.microsoft.com/") }, label = { Text("Copilot") })
            }
            Spacer(Modifier.height(8.dp))

            if (showMultiAi) {
                AlertDialog(
                    onDismissRequest = { showMultiAi = false },
                    title = { Text("Multi-AI Hub | أدوات الذكاء الاصطناعي", color = Color.White) },
                    text = {
                        Column(modifier = Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                            Text("المحادثة والبحث", color = Color(0xFF2CB67D), fontWeight = FontWeight.Bold)
                            AiDirectoryButton("Gemini — فهم الصور والبحث", "https://gemini.google.com/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("ChatGPT — محادثة ومساعدة", "https://chatgpt.com/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Claude — كتابة وتحليل", "https://claude.ai/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Microsoft Copilot", "https://copilot.microsoft.com/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Perplexity — بحث بمصادر", "https://www.perplexity.ai/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Poe — نماذج متعددة", "https://poe.com/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Hugging Face — نماذج مفتوحة", "https://huggingface.co/chat/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Mistral Le Chat", "https://chat.mistral.ai/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("DeepSeek", "https://chat.deepseek.com/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Meta AI", "https://www.meta.ai/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Grok", "https://grok.com/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("You.com — بحث ومساعد", "https://you.com/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Brave Search — بحث ويب", "https://search.brave.com/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Qwen Chat", "https://chat.qwen.ai/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Kimi AI", "https://www.kimi.com/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Z.ai / GLM", "https://chat.z.ai/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("OpenRouter — نماذج متعددة", "https://openrouter.ai/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Character.AI", "https://character.ai/") { openExternalAiSite(context, it) }
                            Divider()
                            Text("الصور والتصميم", color = Color(0xFF2CB67D), fontWeight = FontWeight.Bold)
                            AiDirectoryButton("Banana AI", "https://www.getbanana.ai/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Google Nano Banana / Gemini", "https://gemini.google.com/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Leonardo AI", "https://leonardo.ai/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Ideogram", "https://ideogram.ai/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Adobe Firefly", "https://firefly.adobe.com/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Clipdrop — أدوات الصور", "https://clipdrop.co/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Recraft", "https://www.recraft.ai/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Krea AI", "https://www.krea.ai/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("OpenArt", "https://openart.ai/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Freepik AI", "https://www.freepik.com/ai") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Tensor.Art", "https://tensor.art/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Canva AI", "https://www.canva.com/ai-image-generator/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Playground AI", "https://playground.com/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Dreamina", "https://dreamina.capcut.com/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Pixlr AI", "https://pixlr.com/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("NightCafe", "https://nightcafe.studio/") { openExternalAiSite(context, it) }
                            Divider()
                            Text("المجسمات ثلاثية الأبعاد", color = Color(0xFF2CB67D), fontWeight = FontWeight.Bold)
                            AiDirectoryButton("Meshy — صورة إلى 3D", "https://www.meshy.ai/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Tripo AI — توليد 3D", "https://www.tripo3d.ai/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Luma AI", "https://lumalabs.ai/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Rodin / Hyper3D", "https://hyper3d.ai/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Spline — تصميم 3D", "https://spline.design/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Mixamo — هيكل وحركات", "https://www.mixamo.com/") { openExternalAiSite(context, it) }
                            Divider()
                            Text("الفيديو والصوت", color = Color(0xFF2CB67D), fontWeight = FontWeight.Bold)
                            AiDirectoryButton("Runway — فيديو", "https://runwayml.com/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Pika — فيديو", "https://pika.art/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Luma Dream Machine", "https://dream-machine.lumalabs.ai/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Kling AI — فيديو", "https://klingai.com/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Hailuo AI — فيديو", "https://hailuoai.video/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("HeyGen — أفاتار وفيديو", "https://www.heygen.com/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("ElevenLabs — أصوات", "https://elevenlabs.io/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Suno — موسيقى", "https://suno.com/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("Udio — موسيقى", "https://www.udio.com/") { openExternalAiSite(context, it) }
                            Divider()
                            Text("مواقع عامة", color = Color(0xFF2CB67D), fontWeight = FontWeight.Bold)
                            AiDirectoryButton("Google Search", "https://www.google.com/") { openExternalAiSite(context, it) }
                            AiDirectoryButton("YouTube", "https://www.youtube.com/") { openExternalAiSite(context, it) }
                            Text("تفتح هذه الأزرار المواقع الرسمية في المتصفح. تسجيل الدخول والحصص المجانية تخضع لشروط كل خدمة؛ لا يتم تجاوز CAPTCHA أو القيود ولا مشاركة مفاتيحك معها تلقائياً.", color = Color.LightGray, fontSize = 12.sp)
                        }
                    },
                    confirmButton = { TextButton(onClick = { showMultiAi = false }) { Text("إغلاق") } },
                    containerColor = Color(0xFF1F242D)
                )
            }

            if (showSettings) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF1F242D)),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("إعدادات جيجي", color = Color.White, fontWeight = FontWeight.Bold)
                        Text("اترك حقل المفتاح فارغاً للاحتفاظ بالمفتاح المحفوظ. المفاتيح مخزّنة مشفّرة ولا نعرضها كاملة.", color = Color(0xFFB8C4D6), fontSize = 10.sp)
                        OutlinedTextField(
                            value = apiKey,
                            onValueChange = { apiKey = it },
                            label = { Text("Gemini API Key (محفوظة بأمان)", color = Color.Gray, fontSize = 11.sp) },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White, unfocusedTextColor = Color.White)
                        )
                        OutlinedTextField(
                            value = meshyKey,
                            onValueChange = { meshyKey = it },
                            label = { Text("Meshy API Key (اختياري لإنشاء GLB)", color = Color.Gray, fontSize = 11.sp) },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White, unfocusedTextColor = Color.White)
                        )
                        OutlinedTextField(
                            value = ghRepo,
                            onValueChange = { ghRepo = it },
                            label = { Text("GitHub repository (owner/repo) للتحديثات", color = Color.Gray, fontSize = 11.sp) },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White, unfocusedTextColor = Color.White)
                        )
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    val result = withContext(Dispatchers.IO) { checkGigiLatestRelease(context, ghRepo) }
                                    addMessage(ChatMsg(result.message, false))
                                    result.apkUrl?.let { openExternalAiSite(context, it) }
                                    showSettings = false
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("فحص تحديثات جيجي من GitHub") }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = dailyDiscovery, onCheckedChange = { dailyDiscovery = it })
                            Column(Modifier.weight(1f)) {
                                Text("بحث وتطوير يومي كل 24 ساعة", color = Color.White, fontSize = 13.sp)
                                Text("يبحث عن خدمات 3D المجانية والرصيد اليومي ويحفظ تقريراً وينبّهك للمراجعة.", color = Color.LightGray, fontSize = 10.sp)
                            }
                        }
                        OutlinedButton(onClick = {
                            val browser = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=free+AI+image+to+3D+GLB+daily+free+credits+avatar+generator"))
                            runCatching { context.startActivity(browser) }
                        }, modifier = Modifier.fillMaxWidth()) {
                            Text("استكشاف مواقع 3D المجانية في المتصفح")
                        }
                        OutlinedButton(onClick = {
                            openExternalAiSite(context, "https://gemini.google.com/")
                        }, modifier = Modifier.fillMaxWidth()) {
                            Text("فتح Gemini / Nano Banana المجاني")
                        }
                        OutlinedButton(onClick = {
                            openChatGptHandoff(
                                context,
                                inputText.ifBlank { "أنا جيجي GIGI AI. أريد الاستفادة من ChatGPT في هذا الطلب، مع الحفاظ على هوية جيجي داخل تطبيقي: ساعدني في البحث أو البرمجة أو تطوير شخصية 3D." }
                            )
                        }, modifier = Modifier.fillMaxWidth()) {
                            Text("استشارة ChatGPT بهذا الطلب")
                        }
                        Text(
                            "ChatGPT يفتح عبر تطبيقه أو قائمة المشاركة بحسابك. لا يمكن للتطبيق استعمال حصة ChatGPT المجانية آلياً كأنها API؛ واجهة ChatGPT وواجهة OpenAI API لهما حسابا استخدام وفوترة منفصلان.",
                            color = Color.LightGray, fontSize = 10.sp
                        )
                        OutlinedButton(onClick = {
                            val folder = File(context.filesDir, "gigi_memory/daily_discovery")
                            val latest = folder.listFiles()?.filter { it.isFile }?.maxByOrNull { it.lastModified() }
                            val report = latest?.readText().orEmpty()
                            addMessage(ChatMsg(if (report.isBlank()) "ما فماش تقرير يومي بعد. فعّل البحث اليومي وانتظر أول دورة، أو اطلب مني: بحث: مواقع مجانية لإنشاء مجسمات 3D." else "تقرير جيجي اليومي\n\n$report", false))
                            showSettings = false
                        }, modifier = Modifier.fillMaxWidth()) {
                            Text("قراءة آخر تقرير يومي من جيجي")
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    val savedGemini = prefs.getString("api_key", "").orEmpty()
                                    val savedMeshy = prefs.getString("meshy_key", "").orEmpty()
                                    prefs.edit()
                                        .putString("api_key", apiKey.trim().ifBlank { savedGemini })
                                        .putString("meshy_key", meshyKey.trim().ifBlank { savedMeshy })
                                        .putString("gh_repo", ghRepo.trim())
                                        .putBoolean("daily_discovery", dailyDiscovery)
                                        .apply()
                                    scheduleGigiDailyDiscovery(context, dailyDiscovery)
                                    createGigiNotificationChannel(context)
                                    if (dailyDiscovery && Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                                        notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    }
                                    showSettings = false
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2CB67D))
                            ) {
                                Text("حفظ الكل", color = Color.White)
                            }
                            TextButton(onClick = {
                                apiKey = prefs.getString("api_key", "").orEmpty()
                                meshyKey = prefs.getString("meshy_key", "").orEmpty()
                                ghRepo = prefs.getString("gh_repo", "").orEmpty()
                                showSettings = false
                            }) {
                                Text("رجوع", color = Color(0xFFB8C4D6))
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
            }

            if (hasGlb) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF151B25)),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth().height(330.dp).padding(bottom = 8.dp)
                ) {
                    Column(Modifier.fillMaxSize().padding(8.dp)) {
                        Text("شخصية جيجي ثلاثية الأبعاد", color = Color.White, fontWeight = FontWeight.Bold)
                        GigiGlbViewer(
                            modelPath = Uri.fromFile(File(context.filesDir, "gigi_character.glb")).toString(),
                            reloadKey = modelReloadKey,
                            modifier = Modifier.weight(1f).fillMaxWidth()
                        )
                        Text("اسحب للدوران وقرّب بإصبعين. الحركات المضمّنة تعمل تلقائياً. تعابير الوجه تتطلب BlendShapes.", color = Color(0xFFB8C4D6), fontSize = 10.sp)
                    }
                }
            }

            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(messages) { msg ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = if (msg.isUser) Arrangement.End else Arrangement.Start
                    ) {
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = if (msg.isUser) Color(0xFF7F5AF0) else Color(0xFF242933)
                            ),
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.widthIn(max = 295.dp)
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                msg.image?.let { bmp ->
                                    Image(
                                        bitmap = bmp.asImageBitmap(),
                                        contentDescription = null,
                                        modifier = Modifier.height(140.dp).fillMaxWidth().clip(RoundedCornerShape(10.dp)),
                                        contentScale = ContentScale.Fit
                                    )
                                    Spacer(Modifier.height(6.dp))
                                }
                                Text(msg.text, color = Color.White, fontSize = 15.sp)
                                if (!msg.isUser) {
                                    Spacer(Modifier.height(6.dp))
                                    Text(
                                        "🔊 استمع",
                                        color = Color(0xFF2CB67D),
                                        fontSize = 12.sp,
                                        modifier = Modifier.clickable { onSpeak(msg.text) }
                                    )
                                }
                            }
                        }
                    }
                }
            }
            if (pendingImage != null) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("🖼️ صورة جاهزة للإرسال", color = Color(0xFF2CB67D), fontSize = 12.sp)
                    Spacer(Modifier.width(8.dp))
                    Text("✕ إلغاء", color = Color(0xFFE53170), fontSize = 12.sp, modifier = Modifier.clickable { pendingImage = null })
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = { micPermLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE53170)),
                    contentPadding = PaddingValues(10.dp)
                ) {
                    Text("🎤", fontSize = 16.sp)
                }
                Spacer(Modifier.width(4.dp))
                Button(
                    onClick = { chatImagePicker.launch("image/*") },
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF3B82F6)),
                    contentPadding = PaddingValues(10.dp)
                ) {
                    Text("📷", fontSize = 16.sp)
                }
                Spacer(Modifier.width(4.dp))
                OutlinedTextField(
                    value = inputText,
                    onValueChange = { inputText = it },
                    placeholder = { Text("اسأل أو (مجسم: ...)", color = Color.Gray, fontSize = 13.sp) },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(24.dp),
                    colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White, unfocusedTextColor = Color.White)
                )
                Spacer(Modifier.width(4.dp))
                Button(
                    onClick = {
                        val p = inputText.trim()
                        inputText = ""
                        sendPrompt(p)
                    },
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2CB67D))
                ) {
                    Text(if (isLoading) "..." else "إرسال", color = Color.White, fontSize = 13.sp)
                }
            }
        }
    }
}
class FloatingGigiService : Service() {
    private var windowManager: WindowManager? = null
    private var floatingContainer: FrameLayout? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        val metrics = resources.displayMetrics
        val boxWidth = (metrics.widthPixels * 0.42).toInt()
        val boxHeight = (metrics.heightPixels * 0.36).toInt()

        val container = FrameLayout(this).apply {
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            cameraDistance = 9000 * metrics.density
        }

        val imageView = ImageView(this).apply {
            val avatarFile = File(filesDir, "gigi_avatar.png")
            if (avatarFile.exists()) {
                setImageBitmap(BitmapFactory.decodeFile(avatarFile.absolutePath))
            } else {
                setImageResource(android.R.drawable.sym_def_app_icon)
            }
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
        }
        container.addView(imageView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        ObjectAnimator.ofPropertyValuesHolder(
            imageView,
            PropertyValuesHolder.ofFloat(View.ROTATION_Y, -12f, 12f),
            PropertyValuesHolder.ofFloat(View.ROTATION_X, -4f, 4f),
            PropertyValuesHolder.ofFloat(View.TRANSLATION_Y, -14f, 14f),
            PropertyValuesHolder.ofFloat(View.SCALE_X, 0.96f, 1.04f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.96f, 1.04f)
        ).apply {
            duration = 2600
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }

        val layoutFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            boxWidth, boxHeight,
            layoutFlag,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 40
            y = 200
        }

        val gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                val launchIntent = Intent(this@FloatingGigiService, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                startActivity(launchIntent)
                return true
            }
        })

        container.setOnTouchListener(object : View.OnTouchListener {
            private var initialX = 0
            private var initialY = 0
            private var initialTouchX = 0f
            private var initialTouchY = 0f

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                gestureDetector.onTouchEvent(event)
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = params.x
                        initialY = params.y
                        initialTouchX = event.rawX
                        initialTouchY = event.rawY
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - initialTouchX
                        val dy = event.rawY - initialTouchY
                        params.x = initialX + dx.toInt()
                        params.y = initialY + dy.toInt()
                        imageView.rotationY = (dx / 12f).coerceIn(-25f, 25f)
                        imageView.rotationX = (-dy / 12f).coerceIn(-25f, 25f)
                        windowManager?.updateViewLayout(container, params)
                        return true
                    }
                }
                return false
            }
        })

        floatingContainer = container
        windowManager?.addView(container, params)
    }

    private fun startForegroundNotification() {
        val channelId = "gigi_overlay_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(channelId, "GIGI 3D Floating", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
        val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
                .setContentTitle("GIGI 3D نشطة على الشاشة")
                .setContentText("انقر مرتين على المجسم لفتح المحادثة")
                .setSmallIcon(android.R.drawable.sym_def_app_icon)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle("GIGI 3D")
                .setSmallIcon(android.R.drawable.sym_def_app_icon)
                .build()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(1, notification)
        }
    }

    override fun onDestroy() {
        floatingContainer?.let { windowManager?.removeView(it) }
        super.onDestroy()
    }
}
private fun generateGlbFromImage(context: Context, meshyKey: String, image: Bitmap, description: String): String {
    if (meshyKey.isBlank()) return "لإنشاء مجسم ثلاثي الأبعاد حقيقي بصيغة GLB، أضيفي مفتاح Meshy API في الإعدادات. مفتاح Gemini مخصص للفهم والتحليل ولا يحوّل الصور وحده إلى مجسمات. خدمة Meshy قد تستهلك credits حسب خطتك."
    return try {
        val client = createWifiOnlyHttpClient(context, 30, 60, 420)
            ?: return "محمود، يلزم اتصال Wi-Fi صالح لإنشاء المجسم. لم نستعمل بيانات الهاتف."
        val ratio = minOf(1f, 1024f / maxOf(image.width, image.height).toFloat())
        val scaled = if (ratio < 1f) Bitmap.createScaledBitmap(
            image,
            (image.width * ratio).toInt().coerceAtLeast(1),
            (image.height * ratio).toInt().coerceAtLeast(1),
            true
        ) else image
        val stream = ByteArrayOutputStream()
        // PNG preserves the transparent background of GIGI's approved avatar.
        scaled.compress(Bitmap.CompressFormat.PNG, 100, stream)
        if (scaled !== image) scaled.recycle()
        val dataUri = "data:image/png;base64," + Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP)
        val bodyJson = JSONObject()
            .put("image_url", dataUri)
            .put("ai_model", "meshy-7.5")
            .put("should_texture", true)
            .put("texture_model", "meshy-7")
            .put("pose_mode", "t-pose")
            .put("should_remesh", true)
            .put("target_polycount", 30000)
            .put("target_formats", JSONArray().put("glb"))
        val create = Request.Builder().url("https://api.meshy.ai/openapi/v2/image-to-3d")
            .header("Authorization", "Bearer $meshyKey")
            .post(bodyJson.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        val taskId = client.newCall(create).execute().use { res ->
            val raw = res.body?.string().orEmpty()
            if (!res.isSuccessful) return "Meshy رفض الطلب (${res.code}): ${raw.take(350)}"
            JSONObject(raw).optString("id").ifBlank { return "Meshy لم يرجع معرّف المهمة." }
        }
        secureGigiPreferences(context).edit().putString("meshy_last_task_id", taskId).apply()
        var glbUrl = ""
        var lastStatus = "PENDING"
        for (attempt in 0 until 36) {
            Thread.sleep(5000)
            val poll = Request.Builder().url("https://api.meshy.ai/openapi/v2/tasks/$taskId")
                .header("Authorization", "Bearer $meshyKey").get().build()
            val task = client.newCall(poll).execute().use { res ->
                val raw = res.body?.string().orEmpty()
                if (!res.isSuccessful) return "تعذر متابعة مهمة Meshy (${res.code}): ${raw.take(250)}"
                JSONObject(raw)
            }
            lastStatus = task.optString("status", "UNKNOWN")
            if (lastStatus == "SUCCEEDED") {
                glbUrl = task.optJSONObject("output")?.optJSONObject("model_urls")?.optString("glb").orEmpty()
                break
            }
            if (lastStatus == "FAILED" || lastStatus == "CANCELED") return "فشل إنشاء المجسم: ${task.optJSONObject("task_error")?.toString() ?: "حالة المهمة $lastStatus"}"
        }
        if (glbUrl.isBlank()) return "مازال إنشاء المجسم ما كملش بعد 3 دقائق. رقم المهمة: $taskId والحالة: $lastStatus. عاود المحاولة لاحقاً."
        // Automatically request a Mixamo-compatible humanoid rig with walking/running clips.
        val rigBody = JSONObject().put("input_task_id", taskId).put("height_meters", 1.7).put("skeleton_template", "mixamo")
        val rigReq = Request.Builder().url("https://api.meshy.ai/openapi/v2/rigging").header("Authorization", "Bearer $meshyKey")
            .post(rigBody.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        val rigId = client.newCall(rigReq).execute().use { res ->
            val raw = res.body?.string().orEmpty()
            if (!res.isSuccessful) return "تم إنشاء المجسم الأساسي لكن فشل طلب الهيكل العظمي (${res.code}): ${raw.take(250)}. المهمة الأصلية: $taskId"
            JSONObject(raw).optString("id").ifBlank { return "تم إنشاء المجسم، لكن Meshy لم يرجع رقم مهمة التحريك." }
        }
        secureGigiPreferences(context).edit().putString("meshy_last_task_id", taskId).putString("meshy_last_rig_id", rigId).apply()
        var rigUrl = ""
        var rigStatus = "PENDING"
        for (attempt in 0 until 48) {
            Thread.sleep(5000)
            val poll = Request.Builder().url("https://api.meshy.ai/openapi/v2/tasks/$rigId").header("Authorization", "Bearer $meshyKey").get().build()
            val rig = client.newCall(poll).execute().use { res ->
                val raw = res.body?.string().orEmpty()
                if (!res.isSuccessful) return "تعذر متابعة الهيكل العظمي (${res.code}). رقم المهمة: $rigId"
                JSONObject(raw)
            }
            rigStatus = rig.optString("status", "UNKNOWN")
            if (rigStatus == "SUCCEEDED") {
                val rigOutput = rig.optJSONObject("output") ?: JSONObject()
                rigUrl = rigOutput.optString("rigged_character_glb_url")
                val clips = rigOutput.optJSONObject("basic_animations")
                clips?.optString("walking_glb_url")?.takeIf { it.startsWith("http") }?.let { url ->
                    client.newCall(Request.Builder().url(url).get().build()).execute().use { r -> if (r.isSuccessful) r.body?.bytes()?.let { File(context.filesDir, "gigi_walking.glb").writeBytes(it) } }
                }
                clips?.optString("running_glb_url")?.takeIf { it.startsWith("http") }?.let { url ->
                    client.newCall(Request.Builder().url(url).get().build()).execute().use { r -> if (r.isSuccessful) r.body?.bytes()?.let { File(context.filesDir, "gigi_running.glb").writeBytes(it) } }
                }
                break
            }
            if (rigStatus == "FAILED" || rigStatus == "CANCELED") return "تم إنشاء المجسم لكن تعذّر تجهيز العظام تلقائياً: ${rig.opt("task_error")}. المجسم الأصلي موجود على الخدمة."
        }
        if (rigUrl.isBlank()) return "تم إنشاء المجسم، لكن تجهيز العظام ما زال قيد التنفيذ. رقم المهمة: $rigId والحالة: $rigStatus."
        val bytes = client.newCall(Request.Builder().url(rigUrl).get().build()).execute().use { res ->
            if (!res.isSuccessful) return "اكتمل تجهيز العظام لكن تعذر تنزيل GLB (${res.code})."
            res.body?.bytes() ?: return "ملف GLB فارغ."
        }
        if (bytes.size < 12 || String(bytes.copyOfRange(0, 4), Charsets.US_ASCII) != "glTF") return "الملف الناتج ليس GLB صالحاً."
        File(context.filesDir, "gigi_character.glb").writeBytes(bytes)
        "نجح إنشاء مجسم جيجي وتجهيز هيكل عظمي Mixamo مع حركتي المشي والجري. حُفظ gigi_character.glb داخل مساحة التطبيق، كما حُفظت ملفات الحركات. هذا لا ينشئ وحده blendshapes للوجه أو نظام تبديل قطع الملابس المنفصلة. الوصف: $description."

    } catch (e: Exception) {
        "تعذر إنشاء المجسم: ${e.localizedMessage ?: "خطأ غير معروف"}"
    }
}

private fun changeGigiClothes(context: Context, meshyKey: String, outfit: String): String {
    if (meshyKey.isBlank()) return "أضيفي مفتاح Meshy في الإعدادات لتغيير خامة/مظهر الملابس."
    val taskId = secureGigiPreferences(context).getString("meshy_last_task_id", null)
        ?: return "ما عنديش مجسم مولّد عبر Meshy بعد. ابعثي صورة جيجي واكتبي: مجسم: إنشاء الشخصية."
    if (outfit.isBlank()) return "اكتبي وصف اللباس بعد كلمة لباس: مثلاً لباس: فستان أحمر مع حذاء أبيض."
    return try {
        val client = createWifiOnlyHttpClient(context, 30, 60, 420)
            ?: return "محمود، يلزم اتصال Wi-Fi صالح لتغيير المظهر. لم نستعمل بيانات الهاتف."
        val body = JSONObject().put("input_task_id", taskId).put("texture_prompt", outfit.take(800)).put("texture_model", "meshy-7")
        val request = Request.Builder().url("https://api.meshy.ai/openapi/v2/retexture")
            .header("Authorization", "Bearer $meshyKey")
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        val newTaskId = client.newCall(request).execute().use { res ->
            val raw = res.body?.string().orEmpty()
            if (!res.isSuccessful) return "Meshy لم يقبل تغيير الملابس (${res.code}): ${raw.take(300)}"
            JSONObject(raw).optString("id").ifBlank { return "لم يرجع Meshy رقم مهمة تغيير الملابس." }
        }
        var url = ""
        var status = "PENDING"
        for (attempt in 0 until 36) {
            Thread.sleep(5000)
            val poll = Request.Builder().url("https://api.meshy.ai/openapi/v2/tasks/$newTaskId").header("Authorization", "Bearer $meshyKey").get().build()
            val task = client.newCall(poll).execute().use { res ->
                val raw = res.body?.string().orEmpty()
                if (!res.isSuccessful) return "تعذر متابعة تغيير الملابس (${res.code})."
                JSONObject(raw)
            }
            status = task.optString("status", "UNKNOWN")
            if (status == "SUCCEEDED") { url = task.optJSONObject("output")?.optJSONObject("model_urls")?.optString("glb").orEmpty(); break }
            if (status == "FAILED" || status == "CANCELED") return "فشل تغيير المظهر: ${task.opt("task_error")}"
        }
        if (url.isBlank()) return "تغيير الملابس ما زال قيد التنفيذ. رقم المهمة: $newTaskId"
        // Retexture returns an unrigged mesh; request a fresh rig so the result remains animatable.
        val rigRequest = Request.Builder().url("https://api.meshy.ai/openapi/v2/rigging").header("Authorization", "Bearer $meshyKey")
            .post(JSONObject().put("input_task_id", newTaskId).put("height_meters", 1.7).put("skeleton_template", "mixamo").toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        val outfitRigId = client.newCall(rigRequest).execute().use { res ->
            val raw = res.body?.string().orEmpty()
            if (!res.isSuccessful) return "تغيّر المظهر لكن فشل إعادة تجهيز العظام (${res.code}): ${raw.take(220)}"
            JSONObject(raw).optString("id").ifBlank { return "تغيّر المظهر لكن لم يرجع Meshy مهمة العظام." }
        }
        var riggedUrl = ""
        for (attempt in 0 until 48) {
            Thread.sleep(5000)
            val poll = Request.Builder().url("https://api.meshy.ai/openapi/v2/tasks/$outfitRigId").header("Authorization", "Bearer $meshyKey").get().build()
            val rig = client.newCall(poll).execute().use { res ->
                val raw = res.body?.string().orEmpty()
                if (!res.isSuccessful) return "تعذرت متابعة هيكل نسخة اللباس (${res.code})."
                JSONObject(raw)
            }
            val state = rig.optString("status")
            if (state == "SUCCEEDED") {
                riggedUrl = rig.optJSONObject("output")?.optString("rigged_character_glb_url").orEmpty()
                break
            }
            if (state == "FAILED" || state == "CANCELED") return "تغيرت الخامة لكن فشل تجهيز العظام: ${rig.opt("task_error")}"
        }
        if (riggedUrl.isBlank()) return "تغير اللباس، وتجهيز العظام ما زال جارياً. رقم المهمة: $outfitRigId"
        val bytes = client.newCall(Request.Builder().url(riggedUrl).get().build()).execute().use { res ->
            if (!res.isSuccessful) return "اكتمل التغيير لكن تعذر تنزيل النموذج (${res.code})."
            res.body?.bytes() ?: return "ملف GLB فارغ."
        }
        if (bytes.size < 12 || String(bytes.copyOfRange(0, 4), Charsets.US_ASCII) != "glTF") return "ملف GLB الناتج غير صالح."
        File(context.filesDir, "gigi_character.glb").writeBytes(bytes)
        secureGigiPreferences(context).edit().putString("meshy_last_task_id", newTaskId).putString("meshy_last_rig_id", outfitRigId).apply()
        "تم إنشاء نسخة جديدة من مظهر جيجي وتجهيز هيكل Mixamo من جديد. الوصف: $outfit. هذا يغيّر الخامة/المظهر، وليس ملابس منفصلة قابلة للنزع مثل نظام ألعاب ثلاثي الأبعاد. قد يستهلك رصيداً إضافياً لـ Retexture وRigging."
    } catch (e: Exception) { "تعذر تغيير الملابس: ${e.localizedMessage}" }
}

private data class GigiReleaseCheck(val message: String, val apkUrl: String? = null)

private fun compareVersionTags(latestTag: String, currentVersion: String): Int {
    fun parts(value: String) = Regex("\\d+").findAll(value).mapNotNull { it.value.toIntOrNull() }.toList()
    val a = parts(latestTag)
    val b = parts(currentVersion)
    for (i in 0 until maxOf(a.size, b.size)) {
        val av = a.getOrElse(i) { 0 }
        val bv = b.getOrElse(i) { 0 }
        if (av != bv) return av.compareTo(bv)
    }
    return 0
}

private fun checkGigiLatestRelease(context: Context, repository: String): GigiReleaseCheck {
    val cleanRepo = repository.trim().removePrefix("https://github.com/").trimEnd('/')
    if (!Regex("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$").matches(cleanRepo)) {
        return GigiReleaseCheck("اكتب اسم المستودع كاملاً بهذا الشكل: owner/repository. مثال: mahmoudbessais777-lab/اسم-المستودع.")
    }
    val client = createWifiOnlyHttpClient(context, 20, 30, 45)
        ?: return GigiReleaseCheck("يلزم اتصال Wi-Fi صالح لفحص التحديث. لم نستعمل بيانات الهاتف.")
    return try {
        val request = Request.Builder()
            .url("https://api.github.com/repos/$cleanRepo/releases/latest")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "GIGI-AI-Android")
            .get().build()
        client.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) return GigiReleaseCheck("تعذر فحص GitHub (${response.code}). تأكد أن المستودع عام وأن فيه Release منشوراً.")
            val release = JSONObject(raw)
            val tag = release.optString("tag_name").ifBlank { "unknown" }
            val page = release.optString("html_url")
            if (compareVersionTags(tag, "1.11") <= 0) {
                return GigiReleaseCheck("جيجي محدثة حالياً إلى v1.11. آخر إصدار على GitHub: $tag. ${page}")
            }
            val assets = release.optJSONArray("assets") ?: JSONArray()
            var apkUrl: String? = null
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name")
                val url = asset.optString("browser_download_url")
                if (name.endsWith(".apk", true) && url.startsWith("https://")) {
                    apkUrl = url
                    break
                }
            }
            if (apkUrl != null) GigiReleaseCheck("وجدت إصداراً أحدث: $tag. باش نفتحلك تنزيل APK. ثبّت التحديث فقط إذا Android قبل نفس توقيع التطبيق.", apkUrl)
            else GigiReleaseCheck("وجدت إصداراً أحدث: $tag، لكن ما لقيتش APK ضمن ملفات الإصدار. افتح صفحة الإصدار: $page")
        }
    } catch (e: Exception) {
        GigiReleaseCheck("فشل فحص التحديث: ${e.localizedMessage ?: "خطأ اتصال"}.")
    }
}

private const val GIGI_IDENTITY_PROMPT = """
أنت جيجي فقط، اسمك GIGI AI. أنت المساعدة الشخصية داخل تطبيق محمود. خاطبي المستخدم باسم محمود عند الحاجة وباللهجة التونسية الطبيعية.
لا تقولي إنك Neutron أو NVIDIA أو Gemini أو ChatGPT أو أي نموذج/شركة أخرى. أنتِ GIGI AI، واسمك جيجي دائماً. إذا أُرفقت صورة في الطلب، افحصي الصورة المرسلة فعلياً عبر بياناتها ولا تدّعي عدم امتلاك الرؤية. إذا لم تصل بيانات الصورة، اطلبي إعادة إرفاقها بوضوح ولا تختلقي تحليلاً.
إذا سُئلتِ عن هويتك فقولي: أنا جيجي، مساعدتك الشخصية. لا تخلطي بين هويتك وبين اسم محرك الذكاء الذي تستعملينه.
تستعملين نماذج وخدمات مختلفة كمحركات خلفية، لكنها ليست هويتك.
تحدثي بلغة المستخدم، وفضّلي اللهجة التونسية عندما يكتب بها.
حللي الصورة المرفقة مباشرة إذا وصلت إليك. لا تطلبي رابطاً لصورة أرفقها المستخدم.
لا تدّعي تنفيذ بحث أو إنشاء ملف أو تعديل مجسم إلا إذا حصل فعلاً. أسماء Google وYouTube وBanana AI وChatGPT خدمات خارجية وليست هويتك. لا تدّعي أنك استعملت حساب محمود أو حصصه المجانية إلا إذا تم ذلك فعلاً بمسار مصرح به.
إذا ذكر محمود Banana AI أو banane.ai أو getbanana.ai في سياق الذكاء الاصطناعي، فافهمي أنه اسم أداة صور وليس فاكهة. ميّزي بين Banana AI على getbanana.ai وNano Banana داخل Gemini. إذا طلب فتح موقع، وجّهيه إلى الموقع المناسب ولا تجيبي بتفسير حرفي للكلمة.
"""

private fun geminiBaseUrl() = "https://generativelanguage.googleapis.com/v1beta/"

private fun extractGeminiText(responseBody: String): String {
    val obj = JSONObject(responseBody)
    val candidates = obj.optJSONArray("candidates") ?: JSONArray()
    val parts = candidates.optJSONObject(0)
        ?.optJSONObject("content")
        ?.optJSONArray("parts") ?: JSONArray()
    val out = StringBuilder()
    for (i in 0 until parts.length()) {
        val part = parts.optJSONObject(i) ?: continue
        val text = part.optString("text")
        if (text.isNotBlank()) {
            if (out.isNotEmpty()) out.append("\n")
            out.append(text)
        }
    }
    return out.toString().trim()
}

private fun discoverGeminiModels(client: OkHttpClient, key: String): List<String> {
    return runCatching {
        val request = Request.Builder()
            .url("${geminiBaseUrl()}models?pageSize=100")
            .header("x-goog-api-key", key)
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@use emptyList<String>()
            val models = JSONObject(response.body?.string().orEmpty()).optJSONArray("models") ?: JSONArray()
            val available = mutableListOf<String>()
            for (i in 0 until models.length()) {
                val item = models.optJSONObject(i) ?: continue
                val name = item.optString("name").removePrefix("models/")
                val methods = item.optJSONArray("supportedGenerationMethods") ?: JSONArray()
                val supportsGenerate = (0 until methods.length()).any { methods.optString(it) == "generateContent" }
                if (name.startsWith("gemini", ignoreCase = true) && supportsGenerate) available.add(name)
            }
            available.distinct().sortedWith(
                compareBy<String> { if (it.contains("flash", true)) 0 else 1 }
                    .thenByDescending { it }
            ).take(8)
        }
    }.getOrDefault(emptyList())
}

private fun askGeminiWithGoogleSearch(context: Context, key: String, query: String): String {
    if (key.isBlank()) return "محمود، مفتاح Gemini غير محفوظ. افتح الإعدادات وأضفه مرة واحدة."
    return try {
        val client = createWifiOnlyHttpClient(context)
            ?: return "محمود، ما فماش Wi-Fi صالح حالياً. جيجي ما استعملتش بيانات الهاتف."

        val userParts = JSONArray().put(JSONObject().put(
            "text",
            "ابحث في الإنترنت عن الطلب التالي، لخّص المعلومات الحديثة، ميّز بين الحقائق والاحتمالات، وأدرج المصادر وروابطها عند توفرها:\n$query"
        ))
        val payload = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", GIGI_IDENTITY_PROMPT))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", userParts)))
            .put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))

        val modelCandidates = discoverGeminiModels(client, key)
        if (modelCandidates.isEmpty()) return "محمود، مفتاح Gemini لم يرجّع نماذج تدعم generateContent. تأكد من صلاحية المفتاح ومشروع Google AI Studio."
        var lastError = ""
        for (model in modelCandidates) {
            val request = Request.Builder()
                .url("${geminiBaseUrl()}models/$model:generateContent")
                .header("x-goog-api-key", key)
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            client.newCall(request).execute().use { response ->
                val raw = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    val text = extractGeminiText(raw)
                    if (text.isNotBlank()) {
                        val grounding = JSONObject(raw).optJSONArray("candidates")
                            ?.optJSONObject(0)?.optJSONObject("groundingMetadata")
                        val chunks = grounding?.optJSONArray("groundingChunks") ?: JSONArray()
                        val sources = mutableListOf<String>()
                        for (i in 0 until chunks.length()) {
                            val web = chunks.optJSONObject(i)?.optJSONObject("web") ?: continue
                            val title = web.optString("title", "مصدر")
                            val uri = web.optString("uri")
                            if (uri.startsWith("https://") || uri.startsWith("http://")) sources.add("$title: $uri")
                        }
                        return text + if (sources.isNotEmpty()) "\n\nالمصادر:\n" + sources.distinct().joinToString("\n") else ""
                    }
                    lastError = "الخدمة رجّعت إجابة فارغة."
                } else {
                    lastError = "Gemini $model (${response.code}): ${raw.take(220)}"
                    if (response.code !in setOf(400, 404, 429, 500, 502, 503, 504)) break
                }
            }
        }
        "محمود، جيجي ما نجمتش تكمل البحث عبر Gemini. $lastError تأكد من اتصال Wi‑Fi وصلاحية المفتاح أو جرّب بعد قليل."
    } catch (e: Exception) {
        "محمود، صار خلل في البحث عبر الإنترنت: ${e.localizedMessage ?: "اتصال غير متاح"}. ما بدّلتش هويتي وما بعثتش سؤالك لخدمة أخرى."
    }
}

private fun askGeminiSmart(context: Context, key: String, prompt: String, image: Bitmap? = null): String {
    if (key.isBlank()) return "محمود، مفتاح Gemini غير محفوظ. افتح الإعدادات وأضفه مرة واحدة."
    return try {
        val client = createWifiOnlyHttpClient(context)
            ?: return "محمود، ما فماش Wi-Fi صالح حالياً. جيجي ما استعملتش بيانات الهاتف."

        val parts = JSONArray()
        parts.put(JSONObject().put("text", prompt.ifBlank {
            "حلّلي الصورة المرفقة بالتفصيل، وصفي ما يظهر فيها، واقترحي الخطوات الممكنة."
        }))
        if (image != null) {
            val maxSide = 1280
            val ratio = minOf(1f, maxSide.toFloat() / maxOf(image.width, image.height))
            val scaled = if (ratio < 1f) Bitmap.createScaledBitmap(
                image, (image.width * ratio).toInt().coerceAtLeast(1),
                (image.height * ratio).toInt().coerceAtLeast(1), true
            ) else image
            val stream = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.PNG, 100, stream)
            if (scaled !== image) scaled.recycle()
            val imgB64 = Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP)
            parts.put(JSONObject().put("inline_data", JSONObject()
                .put("mime_type", "image/png").put("data", imgB64)))
        }

        val payload = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", GIGI_IDENTITY_PROMPT))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("generationConfig", JSONObject().put("temperature", 0.55).put("maxOutputTokens", 1800))

        val preferredModels = discoverGeminiModels(client, key)
        if (preferredModels.isEmpty()) return "محمود، ما لقيتش نموذج Gemini متاحاً لهذا المفتاح. افتح إعدادات Google AI Studio وتأكد من صلاحية Gemini API."
        var lastError = ""
        for (model in preferredModels) {
            val request = Request.Builder()
                .url("${geminiBaseUrl()}models/$model:generateContent")
                .header("x-goog-api-key", key)
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            client.newCall(request).execute().use { response ->
                val raw = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    val reply = extractGeminiText(raw)
                    if (reply.isNotBlank()) {
                        // Guard the app identity even if a backend model hallucinates another identity.
                        return reply
                            .replace(Regex("(?i)أنا\\s+(?:نيومترون|نيوموترون|neutron|neumotron)[^.!؟\\n]*[.!؟]?"), "أنا جيجي، مساعدتك الشخصية.")
                            .replace(Regex("(?i)(?:نيومترون|نيوموترون|neutron|neumotron)\\s+لغوي"), "جيجي")
                            .replace(Regex("(?i)أنا\\s+نموذج\\s+لغوي[^.!؟\\n]*[.!؟]?"), "أنا جيجي، مساعدتك الشخصية.")
                    }
                    lastError = "إجابة فارغة من $model."
                } else {
                    lastError = "Gemini $model (${response.code}): ${raw.take(220)}"
                    if (response.code !in setOf(400, 404, 429, 500, 502, 503, 504)) break
                }
            }
        }
        "محمود، تعذّر الوصول إلى Gemini حالياً. $lastError تأكد من المفتاح والإنترنت ثم أعد المحاولة. مفاتيحك المحفوظة لم يقع مسحها."
    } catch (e: Exception) {
        "محمود، صار خلل اتصال بـ Gemini: ${e.localizedMessage ?: "اتصال غير متاح"}. مفاتيحك ما زالت محفوظة."
    }
}

@Composable
private fun AiDirectoryButton(label: String, url: String, onOpen: (String) -> Unit) {
    OutlinedButton(
        onClick = { onOpen(url) },
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Text(label, color = Color.White, modifier = Modifier.fillMaxWidth())
    }
}

private fun openChatGptHandoff(context: Context, prompt: String) {
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, "أنا أستعمل تطبيق GIGI AI. ساعدني في الطلب التالي:\n$prompt")
    }
    runCatching {
        context.startActivity(Intent.createChooser(intent, "إرسال الطلب إلى ChatGPT أو تطبيق آخر"))
    }.onFailure {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://chatgpt.com/"))) }
    }
}

private fun openExternalAiSite(context: Context, url: String) {
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
}

@Composable
private fun GigiGlbViewer(modelPath: String, reloadKey: Int, modifier: Modifier = Modifier) {
    val engine = rememberEngine()
    val modelLoader = rememberModelLoader(engine)
    val model = key(reloadKey) { rememberModelInstance(modelLoader, modelPath) }
    val nodeRef = remember(model) { arrayOfNulls<Any>(1) }
    var nodeReady by remember(model) { mutableStateOf(false) }
    var smile by remember(model) { mutableFloatStateOf(0f) }
    var mouthOpen by remember(model) { mutableFloatStateOf(0f) }
    var blink by remember(model) { mutableFloatStateOf(0f) }

    LaunchedEffect(GigiState.isSpeaking) {
        if (GigiState.isSpeaking) {
            var phase = false
            while (GigiState.isSpeaking) {
                phase = !phase
                mouthOpen = if (phase) 0.62f else 0.16f
                delay(115)
            }
        } else mouthOpen = 0f
    }
    LaunchedEffect(model, nodeReady, smile, mouthOpen, blink) {
        val node = nodeRef[0] ?: return@LaunchedEffect
        val weights = FloatArray(52)
        weights[8] = blink
        weights[9] = blink
        weights[23] = mouthOpen
        weights[44] = smile
        weights[45] = smile
        runCatching {
            val method = node.javaClass.methods.firstOrNull { it.name == "setMorphWeights" && it.parameterTypes.size == 2 }
            method?.invoke(node, weights, 0)
        }
    }
    Column(modifier = modifier) {
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            SceneView(modifier = Modifier.fillMaxSize(), engine = engine, modelLoader = modelLoader) {
                model?.let { instance ->
                    ModelNode(
                        modelInstance = instance,
                        scaleToUnits = 1.65f,
                        autoAnimate = true,
                        apply = { nodeRef[0] = this; nodeReady = true }
                    )
                }
            }
            if (model == null) Text("جاري تحميل المجسّم…", color = Color.White, modifier = Modifier.align(Alignment.Center))
        }
        Text("تعابير الوجه (تتطلب ARKit 52 BlendShapes)", color = Color.White, fontSize = 10.sp)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("ابتسامة", color = Color.White, fontSize = 10.sp, modifier = Modifier.width(48.dp))
            Slider(value = smile, onValueChange = { smile = it }, valueRange = 0f..1f, modifier = Modifier.weight(1f))
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("الفم", color = Color.White, fontSize = 10.sp, modifier = Modifier.width(48.dp))
            Slider(value = mouthOpen, onValueChange = { mouthOpen = it }, valueRange = 0f..1f, modifier = Modifier.weight(1f))
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("رمش", color = Color.White, fontSize = 10.sp, modifier = Modifier.width(48.dp))
            Slider(value = blink, onValueChange = { blink = it }, valueRange = 0f..1f, modifier = Modifier.weight(1f))
        }
    }
}
