import os, shutil, base64, re

g = open("app/build.gradle.kts").read()
g = re.sub(r'kotlinOptions\s*\{\s*jvmTarget\s*=\s*"21"\s*\}', '', g)
g += '\nkotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21) } }\n'
open("app/build.gradle.kts", "w").write(g)

b = base64.b64decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==")
for f in ["gigi_reference.png", "gigi_reference_thumb.png"]:
    dest = f"app/src/main/assets/{f}"
    if os.path.exists(f): shutil.move(f, dest)
    else: open(dest, "wb").write(b)

c = open("app/src/main/java/com/bestiati/app/MainActivity.kt", errors="ignore").read()
m = re.search(r'\.dns\s*\{\s*(\w+)\s*->', c)
if m:
    param = m.group(1)
    start = m.start()
    brace_start = c.find('{', start)
    depth = 0
    for i in range(brace_start, len(c)):
        if c[i] == '{': depth += 1
        elif c[i] == '}':
            depth -= 1
            if depth == 0:
                body = c[m.end():i]
                rep = f'.dns(object : okhttp3.Dns {{ override fun lookup({param}: String): List<java.net.InetAddress> = run {{{body}}} }})'
                c = c[:start] + rep + c[i+1:]
                break

helper_code = '''
object GigiCustomMediaState {
    var refreshTick by mutableStateOf(0)
}

@androidx.compose.runtime.Composable
fun GigiCustomAvatarControls() {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val tick = GigiCustomMediaState.refreshTick
    var statusMsg by remember { mutableStateOf("") }
    val glbFile = remember(tick) { java.io.File(ctx.filesDir, "gigi_custom.glb") }
    val imgFile = remember(tick) { java.io.File(ctx.filesDir, "gigi_face_ref.png") }

    val glbLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                ctx.contentResolver.openInputStream(uri)?.use { inp ->
                    java.io.FileOutputStream(glbFile).use { out -> inp.copyTo(out) }
                }
                GigiCustomMediaState.refreshTick++
                statusMsg = "✅ تم تشغيل المجسم 3D"
            }.onFailure { statusMsg = "❌ خطأ في تحميل GLB" }
        }
    }
    val imgLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            runCatching {
                ctx.contentResolver.openInputStream(uri)?.use { inp ->
                    java.io.FileOutputStream(imgFile).use { out -> inp.copyTo(out) }
                }
                GigiCustomMediaState.refreshTick++
                statusMsg = "✅ تم عرض الصورة المرجعية"
            }.onFailure { statusMsg = "❌ خطأ في تحميل الصورة" }
        }
    }

    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)) {
        if (glbFile.exists() && glbFile.length() > 0L) {
            key(tick) {
                val engine = rememberEngine()
                val modelLoader = rememberModelLoader(engine)
                val modelInstance = rememberModelInstance(modelLoader = modelLoader, file = glbFile)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(180.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF1E1B4B))
                ) {
                    if (modelInstance != null) {
                        SceneView(
                            modifier = Modifier.fillMaxSize(),
                            engine = engine,
                            modelLoader = modelLoader,
                            childNodes = listOf(remember(modelInstance) { ModelNode(modelInstance = modelInstance, scaleToUnits = 1.0f) })
                        )
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
            }
        } else if (imgFile.exists() && imgFile.length() > 0L) {
            val bmp = remember(tick) { android.graphics.BitmapFactory.decodeFile(imgFile.absolutePath) }
            if (bmp != null) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = "Avatar",
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(150.dp)
                        .clip(RoundedCornerShape(12.dp)),
                    contentScale = ContentScale.Crop
                )
                Spacer(modifier = Modifier.height(6.dp))
            }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Button(
                onClick = { glbLauncher.launch(arrayOf("*/*")) },
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF4F46E5))
            ) { Text("📂 استيراد GLB", fontSize = 11.sp, color = Color.White) }
            Button(
                onClick = { imgLauncher.launch("image/*") },
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0D9488))
            ) { Text("🖼️ صورة للوجه", fontSize = 11.sp, color = Color.White) }
        }
        Spacer(modifier = Modifier.height(4.dp))
        Button(
            onClick = {
                runCatching {
                    secureGigiPreferences(ctx).edit().putBoolean("custom_avatar_saved", true).apply()
                    GigiCustomMediaState.refreshTick++
                    statusMsg = "💾 تم الحفظ وتحديث العرض"
                }.onFailure { statusMsg = "❌ تعذر الحفظ" }
            },
            modifier = Modifier.fillMaxWidth().height(36.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF16A34A))
        ) { Text("💾 حفظ", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color.White) }
        if (statusMsg.isNotEmpty()) {
            Text(statusMsg, color = Color(0xFF34D399), fontSize = 11.sp, modifier = Modifier.padding(top = 2.dp))
        }
    }
}
'''

c = c + "\n" + helper_code
target = 'Text("هذه جيجي — صورتها المرجعية"'
idx = c.find(target)
if idx != -1:
    close_idx = c.find(')', idx)
    if close_idx != -1:
        c = c[:close_idx+1] + '\nGigiCustomAvatarControls()' + c[close_idx+1:]

open("app/src/main/java/com/bestiati/app/MainActivity.kt", "w").write(c)

acts = re.findall(r"class\s+(\w+)\s*:\s*(?:ComponentActivity|AppCompatActivity|Activity)", c)
srvs = re.findall(r"class\s+(\w+)\s*:\s*Service", c)
rcvs = re.findall(r"class\s+(\w+)\s*:\s*BroadcastReceiver", c)

os.makedirs("app/src/main", exist_ok=True)
ns = "http://" + "schemas.android." + "com/apk/res/android"
manifest = f'<?xml version="1.0" encoding="utf-8"?>\n<manifest xmlns:android="{ns}">\n    <uses-permission android:name="android.permission.INTERNET" />\n    <application android:allowBackup="true" android:label="GIGI" android:theme="@android:style/Theme.Material.Light.NoActionBar">\n'

for a in acts:
    if a == "MainActivity":
        manifest += f'        <activity android:name=".{a}" android:exported="true"><intent-filter><action android:name="android.intent.action.MAIN" /><category android:name="android.intent.category.LAUNCHER" /></intent-filter></activity>\n'
    else:
        manifest += f'        <activity android:name=".{a}" android:exported="false" />\n'
for s in srvs:
    manifest += f'        <service android:name=".{s}" android:exported="false" />\n'
for r in rcvs:
    manifest += f'        <receiver android:name=".{r}" android:exported="false" />\n'
manifest += '    </application>\n</manifest>\n'
open("app/src/main/AndroidManifest.xml", "w").write(manifest)
