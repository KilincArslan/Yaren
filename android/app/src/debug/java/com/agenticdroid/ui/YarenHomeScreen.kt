package com.agenticdroid.ui

import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Resources
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import com.agenticdroid.HomeApp
import com.agenticdroid.YarenHomeActivity
import com.agenticdroid.ui.theme.YarenColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun HomePreviewMenu() {
    val context = LocalContext.current
    MenuItem("Yaren Ana Ekranı", "Ana ekranı dene ve istersen varsayılan olarak seç.") {
        context.startActivity(Intent(context, YarenHomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

@Composable
internal fun YarenHomeScreen(
    defaultHome: Boolean, homePress: Int, inventoryRevision: Int, notice: String?,
    loadApps: () -> List<HomeApp>, openApp: (HomeApp) -> Unit,
    talk: () -> Unit, write: () -> Unit, openYaren: () -> Unit, openSettings: () -> Unit, changeHome: () -> Unit,
) {
    var drawer by rememberSaveable(homePress) { mutableStateOf(false) }
    var menu by remember(homePress) { mutableStateOf(false) }
    val c = YarenColors.current
    BackHandler(enabled = drawer || defaultHome) { drawer = false }
    BoxWithConstraints(
        Modifier.fillMaxSize().background(c.panel).safeDrawingPadding().imePadding(),
        contentAlignment = Alignment.TopCenter,
    ) {
        val page = Modifier.widthIn(max = 600.dp).fillMaxWidth()
        val stackActions = LocalDensity.current.fontScale >= 1.5f || maxWidth < 330.dp
        if (drawer) {
            HomeDrawer(page.fillMaxHeight(), inventoryRevision, notice, loadApps, openApp) { drawer = false }
        } else {
            val availableHeight = maxHeight
            val compact = availableHeight < 480.dp
            Column(
                page.verticalScroll(rememberScrollState()).heightIn(min = availableHeight)
                    .padding(horizontal = 24.dp, vertical = if (compact) 8.dp else 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Ana ekran", style = MaterialTheme.typography.titleMedium, color = c.muted, modifier = Modifier.weight(1f))
                    Box {
                        IconButton(onClick = { menu = true }, modifier = Modifier.semantics { contentDescription = "Ana ekran seçenekleri" }) {
                            Canvas(Modifier.size(22.dp)) {
                                for (i in 1..3) drawCircle(c.text, 1.7.dp.toPx(), Offset(size.width * i / 4, center.y))
                            }
                        }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text("Yaren uygulaması") }, onClick = { menu = false; openYaren() })
                            DropdownMenuItem(text = { Text("Telefon ayarları") }, onClick = { menu = false; openSettings() })
                            DropdownMenuItem(text = { Text("Ana ekranı değiştir") }, onClick = { menu = false; changeHome() })
                        }
                    }
                }
                Spacer(Modifier.weight(1f))
                YarenAvatar(size = if (compact) 90.dp else 172.dp, decorative = true)
                Text(
                    "Yaren", style = MaterialTheme.typography.displayMedium, fontWeight = FontWeight.Bold,
                    modifier = Modifier.semantics { heading() },
                )
                Spacer(Modifier.height(if (compact) 16.dp else 32.dp))
                if (stackActions) {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        YarenButton("Yaren’le konuş", talk, icon = IconKind.Mic)
                        YarenButton("Yazarak sor", write, kind = ButtonKind.Tonal, icon = IconKind.Chat)
                    }
                } else {
                    Row(Modifier.widthIn(max = 430.dp).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        YarenButton("Konuş", talk, Modifier.weight(1f), icon = IconKind.Mic)
                        YarenButton("Yazarak sor", write, Modifier.weight(1f), kind = ButtonKind.Tonal, icon = IconKind.Chat)
                    }
                }
                Spacer(Modifier.weight(1f))
                Spacer(Modifier.height(18.dp))
                if (notice != null) HomeNotice(notice)
                OutlinedButton(
                    onClick = { drawer = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                    shape = RoundedCornerShape(24.dp),
                ) {
                    Canvas(Modifier.size(18.dp)) {
                        val cell = size.width * .40f
                        for (x in 0..1) for (y in 0..1) {
                            drawRoundRect(c.accent, Offset(x * (size.width - cell), y * (size.height - cell)),
                                Size(cell, cell), CornerRadius(1.6.dp.toPx()))
                        }
                    }
                    Spacer(Modifier.width(10.dp))
                    Text("Uygulamalar", style = MaterialTheme.typography.titleMedium)
                }
                if (!defaultHome) TextButton(onClick = changeHome, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("Varsayılan ana ekran yap")
                }
            }
        }
    }
}

@Composable
private fun HomeNotice(message: String) {
    Text(message, color = YarenColors.current.muted, style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.padding(vertical = 8.dp).semantics { liveRegion = LiveRegionMode.Polite })
}

@Composable
private fun HomeDrawer(
    modifier: Modifier, revision: Int, notice: String?, loadApps: () -> List<HomeApp>,
    openApp: (HomeApp) -> Unit, back: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val apps by produceState<List<HomeApp>?>(null, revision) {
        value = withContext(Dispatchers.IO) { loadApps() }
    }
    val largeText = LocalDensity.current.fontScale >= 1.5f
    val result = remember(apps, query) { apps?.filter { it.label.contains(query.trim(), ignoreCase = true) } }
    Column(modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Uygulamalar", style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.weight(1f).semantics { heading() })
            TextButton(onClick = back, modifier = Modifier.heightIn(min = 48.dp)) { Text("Geri") }
        }
        YarenTextField(query, { query = it }, label = "Uygulama ara", singleLine = true)
        if (notice != null) HomeNotice(notice)
        when {
            result == null -> HomeNotice("Uygulamalar yükleniyor…")
            result.isEmpty() -> HomeNotice("Uygulama bulunamadı.")
            else -> LazyVerticalGrid(
                columns = if (largeText) GridCells.Fixed(1) else GridCells.Adaptive(82.dp),
                contentPadding = PaddingValues(vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                items(result, key = { it.component.flattenToString() }) { app ->
                    val target = Modifier.clip(RoundedCornerShape(16.dp)).clickable(role = Role.Button) { openApp(app) }
                    if (largeText) {
                        Row(target.fillMaxWidth().heightIn(min = 68.dp).padding(8.dp),
                            horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                            HomeAppIcon(app, revision)
                            Text(app.label, style = MaterialTheme.typography.bodyLarge)
                        }
                    } else {
                        Column(target.padding(horizontal = 3.dp, vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            HomeAppIcon(app, revision)
                            Spacer(Modifier.height(5.dp))
                            Text(app.label, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeAppIcon(app: HomeApp, revision: Int) {
    val pm = LocalContext.current.packageManager
    val pixels = with(LocalDensity.current) { 46.dp.roundToPx() }
    val icon by produceState<ImageBitmap?>(null, app.component, pixels, revision) {
        value = withContext(Dispatchers.IO) {
            val drawable = try {
                pm.getActivityIcon(app.component)
            } catch (_: PackageManager.NameNotFoundException) {
                pm.defaultActivityIcon
            } catch (_: Resources.NotFoundException) {
                pm.defaultActivityIcon
            }
            drawable.toBitmap(pixels, pixels).asImageBitmap()
        }
    }
    val bitmap = icon
    if (bitmap == null) Spacer(Modifier.size(46.dp).background(YarenColors.current.accentSoft, CircleShape))
    else Image(bitmap, contentDescription = null, modifier = Modifier.size(46.dp))
}
