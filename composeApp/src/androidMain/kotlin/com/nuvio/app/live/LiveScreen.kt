package com.nuvio.app.live

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.*
import java.util.Locale
import java.text.SimpleDateFormat
import java.util.Date

@Composable
internal fun LiveScreen(
    live: LiveSession, revision: Int, pip: Boolean, canPip: Boolean,
    back: () -> Unit, configure: () -> Unit, enterPip: () -> Unit, immersive: (Boolean) -> Unit
) {
    val config = LocalConfiguration.current
    val landscape = config.screenWidthDp > config.screenHeightDp
    var expanded by remember { mutableStateOf(false) }
    val full = landscape || expanded || pip
    var controls by remember { mutableStateOf(true) }
    var drawer by remember { mutableStateOf(false) }
    var sources by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableIntStateOf(0) }
    var searching by remember { mutableStateOf(false) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()/1000) }
    val list = rememberLazyListState()
    val colors = MaterialTheme.colorScheme
    val rows = remember(query,filter,live.stars,live.recent,live) {
        val order = if (filter == 2) live.recent.mapNotNull { id ->
            live.channels.indexOfFirst { it.id == id }.takeIf { it >= 0 }
        } else live.channels.indices.toList()
        val tr = Locale.forLanguageTag("tr")
        val term = query.trim().lowercase(tr)
        order.filter { i ->
            val row = live.channels[i]
            (filter != 1 || row.id in live.stars) &&
                (row.name.lowercase(tr).contains(term) || live.store.numbers[i].toString().startsWith(term))
        }
    }
    val active = live.index
    val schedule = schedule(live,live.channel.name,revision)
    val program = schedule?.current(now)
    val clock = remember { SimpleDateFormat("HH:mm",Locale.getDefault()) }
    val pos = rows.indexOf(active)
    LaunchedEffect(active,drawer,filter,query,full) {
        if (rows.isNotEmpty() && (!full || drawer)) list.scrollToItem(if (query.isBlank()) (pos-1).coerceAtLeast(0) else 0)
    }
    LaunchedEffect(active,revision) {
        if (live.burst) delay(75)
        withContext(Dispatchers.IO) {
            val names = (-3..3).map { live.channels[(active+it).mod(live.channels.size)].name }
            runCatching { live.guide.read(names) { isActive } }
        }
    }
    LaunchedEffect(Unit) {
        while (isActive) {
            now = System.currentTimeMillis()/1000
            delay(1000L*(60-now%60))
        }
    }
    DisposableEffect(full) {
        immersive(full)
        onDispose { immersive(false) }
    }
    LaunchedEffect(full,controls,drawer,active,live.frame,sources) {
        if (full && controls && !drawer && live.frame && !sources) { delay(4000);controls=false }
    }
    fun zap(delta: Int) {
        // Multiple clicks may arrive before Compose renders the new selection.
        val favorites = if (filter == 1 && query.isEmpty()) rows else emptyList()
        live.select(zapTarget(live.index, delta, live.channels.size, favorites))
        controls=true
    }
    BackHandler {
        when {
            sources -> sources=false
            searching -> {searching=false;query=""}
            drawer -> drawer=false
            expanded -> expanded=false
            else -> back()
        }
    }
    val ChannelPanel: @Composable (Modifier) -> Unit = { panel ->
            Column(panel) {
                if(searching) {
                    OutlinedTextField(query,{query=it},Modifier.fillMaxWidth().padding(horizontal=12.dp),singleLine=true,
                        placeholder={Text("Kanal adı veya numarası")},trailingIcon={
                            IconButton(onClick={query="";searching=false}){Icon(Icons.Default.Close,"Kapat")}
                        })
                } else Row(Modifier.fillMaxWidth().padding(horizontal=8.dp),verticalAlignment=Alignment.CenterVertically) {
                    listOf("Tümü","Favoriler","Son").forEachIndexed { i,title ->
                        TextButton(onClick={filter=i}) {
                            Text(title,color=if(filter==i) colors.primary else colors.onSurfaceVariant,
                                fontWeight=if(filter==i) FontWeight.Bold else FontWeight.Normal)
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    IconButton(onClick={searching=true}){Icon(Icons.Default.Search,"Kanal ara")}
                    if(full) IconButton(onClick={drawer=false}){Icon(Icons.Default.Close,"Kapat")}
                }
                if(rows.isEmpty()) Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) {
                    Text(if(query.isNotBlank()) "Kanal bulunamadı" else if(filter==1) "Kalbe dokunarak favori ekle" else "Henüz izleme yok")
                }
                LazyColumn(state=list,modifier=Modifier.fillMaxWidth(),contentPadding=PaddingValues(8.dp)) {
                    items(rows,key={live.channels[it].id}) { i ->
                        val row=live.channels[i]
                        val epg=schedule(live,row.name,revision)
                        val onAir=epg?.current(now)
                        val selected=i==active
                        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                            .background(if(selected) colors.primary.copy(alpha=.14f) else Color.Transparent)
                            .clickable { if(i!=live.index || live.failed) live.select(i);drawer=false;controls=true;searching=false;query="" }
                            .padding(start=10.dp,end=4.dp).height(68.dp),verticalAlignment=Alignment.CenterVertically) {
                            Text(live.store.numbers[i].toString(),Modifier.width(35.dp),style=MaterialTheme.typography.labelMedium,
                                color=if(selected) colors.primary else colors.onSurfaceVariant)
                            Box(Modifier.size(50.dp,36.dp).clip(RoundedCornerShape(8.dp)).background(colors.surfaceVariant),contentAlignment=Alignment.Center) {
                                val logo=epg?.logo
                                if(logo==null) Text(row.name.take(2),style=MaterialTheme.typography.labelSmall)
                                else Image(logo.asImageBitmap(),null,Modifier.fillMaxSize().padding(3.dp),contentScale=ContentScale.Fit)
                            }
                            Column(Modifier.weight(1f).padding(horizontal=10.dp)) {
                                Text(row.name,fontWeight=FontWeight.SemiBold,maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.bodyMedium)
                                Text(onAir?.title.orEmpty(),maxLines=1,minLines=1,overflow=TextOverflow.Ellipsis,
                                    style=MaterialTheme.typography.bodySmall,color=colors.onSurfaceVariant)
                            }
                            IconButton(onClick={live.star(row.id)}) {
                                Icon(if(row.id in live.stars) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                                    "Favori",Modifier.size(19.dp),tint=if(row.id in live.stars) colors.primary else colors.onSurfaceVariant)
                            }
                        }
                    }
                }
            }

    }
    Box(Modifier.fillMaxSize().background(if(full) Color.Black else colors.background)) {
        Column(if(full) Modifier.fillMaxSize() else Modifier.fillMaxSize().safeDrawingPadding()) {
            if (!full) Row(Modifier.fillMaxWidth().padding(horizontal=6.dp),verticalAlignment=Alignment.CenterVertically) {
                IconButton(onClick=back){Icon(Icons.Default.ArrowBack,"Geri")}
                Text("Canlı TV",Modifier.weight(1f),style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.Bold)
                IconButton(onClick=configure){Icon(Icons.Default.Settings,"Yayın ayarları")}
            }
            Box((if(full) Modifier.fillMaxSize() else Modifier.fillMaxWidth().aspectRatio(16f/9f))
                .background(Color.Black)) {
                AndroidView(factory={ctx -> PlayerView(ctx).apply {
                    useController=false
                    setKeepContentOnPlayerReset(false)
                    setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                }},modifier=Modifier.fillMaxSize(),onReset=null,onRelease={it.player=null},
                    update={it.player=live.player;it.keepScreenOn=!live.failed})
                if (!live.frame) Box(Modifier.fillMaxSize().background(Color.Black),contentAlignment=Alignment.Center) {
                    if (!live.failed) Column(horizontalAlignment=Alignment.CenterHorizontally) {
                        CircularProgressIndicator(Modifier.size(26.dp),strokeWidth=2.dp)
                        Spacer(Modifier.height(10.dp))
                        Text(live.channel.name, color=Color.White,style=MaterialTheme.typography.titleMedium)
                    }
                }
                if(!pip) {
                    Box(Modifier.fillMaxSize().clickable {
                        if (drawer) drawer=false else controls=!controls
                    })
                    if (controls || !live.frame) {
                        Row(Modifier.align(Alignment.TopEnd).then(if(full) Modifier.safeDrawingPadding() else Modifier)
                            .padding(6.dp).background(Color.Black.copy(alpha=.55f),RoundedCornerShape(24.dp)),
                            verticalAlignment=Alignment.CenterVertically) {
                            if (full) {
                                IconButton(onClick={if(expanded && !landscape) expanded=false else back()}) {Icon(Icons.Default.ArrowBack,"Geri",tint=Color.White)}
                                IconButton(onClick={drawer=!drawer}) {Icon(Icons.Default.List,"Kanallar",tint=Color.White)}
                                IconButton(onClick={sources=true}) {Icon(Icons.Default.Tune,"Kaynak seç",tint=Color.White)}
                                IconButton(onClick=configure) {Icon(Icons.Default.Settings,"Yayın ayarları",tint=Color.White)}
                            }
                            if (canPip && live.frame) IconButton(onClick=enterPip) {
                                Icon(Icons.Default.PictureInPictureAlt,"Küçük pencere",tint=Color.White)
                            }
                            if (!landscape) IconButton(onClick={expanded=!expanded}) {
                                Icon(if(expanded) Icons.Default.FullscreenExit else Icons.Default.Fullscreen,"Tam ekran",tint=Color.White)
                            }
                        }
                        if(full && !drawer) Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                            .background(Color.Black.copy(alpha=.72f)).safeDrawingPadding().padding(horizontal=12.dp),
                            verticalAlignment=Alignment.CenterVertically) {
                            Column(Modifier.weight(1f).padding(vertical=10.dp)) {
                                Text("${live.store.numbers[active]}   ${live.channel.name}",color=Color.White,fontWeight=FontWeight.Bold,maxLines=1)
                                Text(program?.title ?: live.message,color=Color.LightGray,maxLines=1)
                            }
                            IconButton(onClick={zap(-1)}){Icon(Icons.Default.SkipPrevious,"Önceki",tint=Color.White)}
                            IconButton(onClick={zap(1)}){Icon(Icons.Default.SkipNext,"Sonraki",tint=Color.White)}
                        }
                    }
                }
            }
            if(!full) {
                Column(Modifier.padding(horizontal=16.dp,vertical=6.dp)) {
                    Row(verticalAlignment=Alignment.CenterVertically) {
                        Text("${live.store.numbers[active]}   ${live.channel.name}",Modifier.weight(1f),
                            style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.Bold,maxLines=1,overflow=TextOverflow.Ellipsis)
                        IconButton(onClick={live.star(live.channel.id)}){
                            Icon(if(live.channel.id in live.stars) Icons.Default.Favorite else Icons.Default.FavoriteBorder,"Favori",tint=colors.primary)
                        }
                        IconButton(onClick={zap(-1)},enabled=live.channels.size>1){Icon(Icons.Default.SkipPrevious,"Önceki kanal")}
                        IconButton(onClick={zap(1)},enabled=live.channels.size>1){Icon(Icons.Default.SkipNext,"Sonraki kanal")}
                    }
                    Text(program?.title.orEmpty(),maxLines=1,minLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.bodyMedium)
                    val info = program?.let {
                        clock.format(Date(it.start*1000))+" – "+clock.format(Date(it.end*1000))+"   •   ${(it.end-now+59)/60} dk kaldı"
                    }.orEmpty()
                    Text(info,style=MaterialTheme.typography.bodySmall,color=colors.onSurfaceVariant,minLines=1,maxLines=1)
                    Spacer(Modifier.height(6.dp))
                    val progress = program?.let { (now-it.start).toFloat()/(it.end-it.start) } ?: 0f
                    LinearProgressIndicator(progress={progress},modifier=Modifier.fillMaxWidth().height(3.dp))
                    Row(verticalAlignment=Alignment.CenterVertically) {
                        TextButton(onClick={sources=true}) {
                            Icon(Icons.Default.Tune,null,Modifier.size(18.dp))
                            Text("  Kaynak ${live.source+1}/${live.channel.urls.size}")
                        }
                        IconButton(onClick={live.toggleLock()}) {
                            Icon(if(live.locked==live.source) Icons.Default.Lock else Icons.Default.LockOpen,"Kaynak kilidi")
                        }
                        Text(live.message.ifEmpty { if(live.locked!=null && !live.pinned) "Geçici yayın" else "" },
                            style=MaterialTheme.typography.labelSmall,maxLines=1,color=colors.onSurfaceVariant)
                    }
                }
                HorizontalDivider()
                ChannelPanel(Modifier.fillMaxWidth().weight(1f))
            }
        }
        if(full && drawer && !pip) {
            ChannelPanel(Modifier.align(Alignment.CenterStart).fillMaxHeight().width(360.dp)
                .background(colors.surface).safeDrawingPadding())
        }
        if(!pip && sources) AlertDialog(onDismissRequest={sources=false},title={Text("Yayın kaynağı")},
            text={Column(Modifier.verticalScroll(rememberScrollState())) {
                live.channel.urls.indices.forEach { i ->
                    Row(Modifier.fillMaxWidth().clickable {if(i!=live.source) live.choose(i);sources=false},
                        verticalAlignment=Alignment.CenterVertically) {
                        RadioButton(i==live.source,null)
                        Text("Kaynak ${i+1}",Modifier.weight(1f).padding(12.dp))
                        if(i==live.locked) Icon(Icons.Default.Lock,"Kilitli")
                    }
                }
                Text("Başka kaynak seçersen mevcut kilit kaldırılır.",style=MaterialTheme.typography.bodySmall)
            }},
            confirmButton={TextButton(onClick={live.toggleLock();sources=false}) {
                Text(if(live.locked==live.source) "Kilidi kaldır" else "Kaynağı kilitle")
            }},dismissButton={TextButton(onClick={sources=false}){Text("Kapat")}})
        if (!pip && live.failed && !sources) {
            var dismissed by remember(active,live.source) { mutableStateOf(false) }
            if(!dismissed) AlertDialog(onDismissRequest={dismissed=true},title={Text("Yayına bağlanılamadı")},
                text={Column {
                    Text(live.channel.name)
                    TextButton(onClick={live.retry()}){Text("Tekrar dene")}
                    if(live.locked!=null && live.channel.urls.size>1) {
                        TextButton(onClick={live.backup(false)}){Text("Bu kez alternatif ara")}
                        TextButton(onClick={live.backup(true)}){Text("Kilidi kaldır ve alternatif ara")}
                    }
                }},confirmButton={TextButton(onClick={dismissed=true}){Text("Kapat")}})
        }
    }
}

@Composable private fun schedule(live: LiveSession,name: String,revision: Int): TvGuide.Schedule? {
    return key(live,name,revision) {
        produceState(live.guide.cached(name)) {
            if (value == null) value = withContext(Dispatchers.IO) {
                runCatching { live.guide.read(listOf(name)) { isActive }; live.guide.cached(name) }.getOrNull()
            }
        }.value
    }
}
