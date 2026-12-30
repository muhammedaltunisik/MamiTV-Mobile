package com.nuvio.app.live

import android.app.PictureInPictureParams
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.nuvio.app.AppEnvironment
import com.nuvio.app.ManagedSources
import kotlinx.coroutines.*

class LiveActivity : ComponentActivity() {
    private var session by mutableStateOf<LiveSession?>(null)
    private var settings by mutableStateOf(false)
    private var pip by mutableStateOf(false)
    private var busy by mutableStateOf(false)
    private var note by mutableStateOf("")
    private var revision by mutableIntStateOf(0)
    private var started = false
    private var refresh: Job? = null
    private val settingsOnly get() = intent.getBooleanExtra("settings",false)
    private val canPip get() = Build.VERSION.SDK_INT >= 26 &&
        packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        settings = settingsOnly
        setContent {
            AppEnvironment {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    val current = session
                    when {
                        settings -> Connection(busy,note,
                            close = { if (settingsOnly || session == null) finish() else settings = false },
                            save = { repo,token -> reload(repo,token) },
                            clear = { disconnect() })
                        current != null -> LiveScreen(current,revision,pip,canPip,
                            back = { finish() }, configure = { settings = true },
                            enterPip = { mini() }, immersive = { full -> bars(full) })
                        else -> Box(contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                    }
                }
            }
        }
        reload()
    }

    private fun bars(full: Boolean) {
        val controller = WindowCompat.getInsetsController(window,window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (full) controller.hide(WindowInsetsCompat.Type.systemBars())
        else controller.show(WindowInsetsCompat.Type.systemBars())
    }

    private fun attach(next: LiveSession?) {
        session?.stop()
        session = next
        if (started && !settings && !settingsOnly) next?.start(this)
    }

    private fun reload(target: String? = null, token: String = "") {
        if (busy) return
        refresh?.cancel()
        refresh = lifecycleScope.launch {
            busy = true
            note = ""
            try {
                val cached = withContext(Dispatchers.IO) { LiveStore(applicationContext) }
                if (target == null && cached.visible.isNotEmpty() && !settingsOnly) attach(LiveSession(this@LiveActivity,cached))
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        if (target == null) ProviderFeed.sync(applicationContext)
                        else ProviderFeed.sync(applicationContext,target,token,true)
                    }
                }
                val store = withContext(Dispatchers.IO) { LiveStore(applicationContext) }
                if (result.isFailure) {
                    note = "Güncellenemedi. Depo adını, okuma iznini ve bağlantını kontrol et."
                    if (session == null) settings = true
                    if (target != null) return@launch
                }
                if (store.visible.isEmpty()) {
                    settings = true
                    return@launch
                }
                if (!settingsOnly && (target != null || store.visible != cached.visible)) {
                    settings = false
                    attach(LiveSession(this@LiveActivity,store))
                }
                if (result.isSuccess) note = "${store.visible.size} kanal  •  ${ManagedSources.entries.size} sağlayıcı"
                val guide = withContext(Dispatchers.IO) {
                    runCatching { ProviderFeed.refreshGuide(applicationContext, target != null) }
                }
                if (guide.getOrNull() == true) {
                    session?.guide?.invalidate()
                    revision++
                }
                if (guide.isFailure) note += "\nRehber yenilenemedi."
            } finally { busy = false }
        }
    }

    private fun disconnect() {
        if (busy) return
        busy = true
        attach(null)
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { ProviderFeed.disconnect(applicationContext) }
                note = "Bağlantı kaldırıldı."
            } finally { busy = false }
        }
    }

    private fun mini() {
        if (Build.VERSION.SDK_INT >= 26 && canPip && session?.frame == true && !settings && !pip) {
            runCatching { enterPictureInPictureMode(PictureInPictureParams.Builder()
                .setAspectRatio(Rational(16,9)).build()) }
        }
    }
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode,newConfig)
        pip = isInPictureInPictureMode
    }
    override fun onStart() {
        super.onStart()
        started = true
        if (!settings) session?.start(this)
    }
    override fun onStop() {
        started = false
        session?.stop()
        super.onStop()
    }
    override fun onDestroy() {
        session?.stop()
        super.onDestroy()
    }

    @Composable private fun PlaybackOptions() {
        val prefs = remember { getSharedPreferences("live_tv", MODE_PRIVATE) }
        val palette = MaterialTheme.colorScheme
        var fast by remember { mutableStateOf(prefs.getBoolean("fastZap",true)) }
        var wifi by remember { mutableStateOf(prefs.getBoolean("warmWifi",true)) }
        var history by remember { mutableStateOf(prefs.getBoolean("history",true)) }
        @Composable fun toggle(title:String, description:String, value:Boolean, enabled:Boolean = true, update:(Boolean)->Unit) {
            Row(Modifier.fillMaxWidth().clickable(enabled=enabled) { update(!value) }.padding(vertical=8.dp),
                verticalAlignment=Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end=12.dp)) {
                    Text(title,style=MaterialTheme.typography.titleSmall)
                    Text("($description)",style=MaterialTheme.typography.bodySmall,color=palette.onSurfaceVariant)
                }
                Switch(checked=value,onCheckedChange=update,enabled=enabled)
            }
        }
        @Composable fun seconds(title:String, hint:String, key:String, initial:Int, options:List<Int>) {
            var current by remember(key) { mutableIntStateOf(prefs.getInt(key,initial)) }
            Text(title,style=MaterialTheme.typography.titleSmall)
            Text("($hint)",style=MaterialTheme.typography.bodySmall,color=palette.onSurfaceVariant)
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                options.forEach { n ->
                    FilterChip(selected=current==n,onClick={
                        current=n
                        prefs.edit().putInt(key,n).apply()
                        if(key=="scanSeconds") ManagedSources.scanSeconds=n
                    },label={Text("$n sn")})
                }
            }
        }
        HorizontalDivider()
        Text("Canlı TV",style=MaterialTheme.typography.titleLarge)
        toggle("Hızlı zap","Daha kısa başlangıç tamponu kullanır. Sık donma olursa kapat.",fast) {
            fast=it; prefs.edit().putBoolean("fastZap",it).apply()
        }
        toggle("Komşu kanalları hazırla","Sınırsız Wi-Fi bağlantısında önceki ve sonraki kanalın DNS adresini çözer. Yayın indirmez.",wifi,fast) {
            wifi=it; prefs.edit().putBoolean("warmWifi",it).apply()
        }
        toggle("Son izlenenler","Ses ve görüntü başlayan kanalları Son sekmesinde tutar.",history) {
            history=it; prefs.edit().putBoolean("history",it).apply()
        }
        seconds("Yedek yayına geçiş","Yükleme veya donma sürerse diğer kaynağı dener.","waitSeconds",12,listOf(8,12,20))
        seconds("Kilitli kaynak","Bu süre sonunda sana sorar. Kendiliğinden kilidi kaldırmaz.","lockSeconds",25,listOf(15,25,45,60))
        HorizontalDivider()
        Text("Film ve dizi",style=MaterialTheme.typography.titleLarge)
        seconds("Sağlayıcı tarama süresi","2 sağlayıcıyla başlar, en fazla 4 sağlayıcıya çıkar. Her birine 15 saniye tanır.","scanSeconds",40,listOf(20,40,60))
        Spacer(Modifier.height(12.dp))
    }

    @Composable private fun Connection(
        loading: Boolean, status: String, close: () -> Unit,
        save: (String,String) -> Unit, clear: () -> Unit
    ) {
        DisposableEffect(Unit) {
            bars(false)
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            session?.stop()
            onDispose {
                window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                if (started && !settings && !isFinishing) session?.start(this@LiveActivity)
            }
        }
        BackHandler { if (!loading) close() }
        val existing = ProviderFeed.repo(this)
        var repo by remember(existing) { mutableStateOf(existing) }
        var key by remember { mutableStateOf("") }
        var confirm by remember { mutableStateOf(false) }
        val normalized = repo.trim().removePrefix("https://github.com/").trimEnd('/').removeSuffix(".git")
        val saved = existing.isNotEmpty() && normalized == existing
        Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().verticalScroll(rememberScrollState())
            .padding(horizontal = 22.dp,vertical = 12.dp),verticalArrangement = Arrangement.spacedBy(14.dp)) {
            IconButton(onClick=close,enabled=!loading) { Icon(Icons.Default.ArrowBack,"Geri") }
            Text("Yayın ayarları",style=MaterialTheme.typography.headlineMedium)
            Text("GitHub bağlantısı",style=MaterialTheme.typography.titleLarge)
            Text("Kanallar, rehber, logolar ve film/dizi sağlayıcıları bu depodan güncellenir. Sonuç bulunamazsa araman ek kataloğa gönderilir.",
                color=MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedTextField(repo,{repo=it},Modifier.fillMaxWidth(),enabled=!loading,singleLine=true,
                label={Text("Depo")},placeholder={Text("kullanıcı/depo")},keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Uri))
            OutlinedTextField(key,{key=it},Modifier.fillMaxWidth(),enabled=!loading,singleLine=true,
                label={Text(if(saved) "Yeni anahtar (isteğe bağlı)" else "GitHub erişim anahtarı")},
                visualTransformation=PasswordVisualTransformation(),keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password))
            Text("Yalnızca bu depoya okuma izni ver. Anahtar bu cihazda şifreli saklanır. GitHub şifreni girme.",
                style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            if (existing.isNotBlank() && !saved) Text("Depo değiştirmek için önce bağlantıyı kaldır.",color=MaterialTheme.colorScheme.error)
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (status.isNotBlank()) Text(status,style=MaterialTheme.typography.bodyMedium)
            Button(onClick={save(normalized,key.trim());key=""},modifier=Modifier.fillMaxWidth().height(52.dp),
                enabled=!loading && (existing.isBlank() || saved) && normalized.matches(Regex("[a-zA-Z0-9-]+/[a-zA-Z0-9_.-]+")) && (saved || key.isNotBlank())) {
                Text(if(saved && key.isBlank()) "Şimdi güncelle" else "Bağlan")
            }
            if (existing.isNotBlank() || ProviderFeed.local(this@LiveActivity)) {
                TextButton(onClick={confirm=true},enabled=!loading) { Text("Bağlantıyı kaldır",color=MaterialTheme.colorScheme.error) }
            }
            PlaybackOptions()
        }
        if (confirm) AlertDialog(onDismissRequest={confirm=false},title={Text("Bağlantı kaldırılsın mı?")},
            text={Text("Bu cihazdaki kanal listesi, favoriler, kilitler ve anahtar silinecek. GitHub deposu değişmeyecek.")},
            confirmButton={TextButton(onClick={confirm=false;key="";repo="";clear()}){Text("Kaldır")}},
            dismissButton={TextButton(onClick={confirm=false}){Text("Vazgeç")}})
    }
}
