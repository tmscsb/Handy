package app.handy.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.handy.HandyApp
import app.handy.MainActivity
import app.handy.R
import app.handy.overlay.HandyAccessibilityService
import kotlinx.coroutines.launch

enum class Section(val label: Int) {
    GENERAL(R.string.nav_general), HISTORY(R.string.nav_history), MODELS(R.string.nav_models), ADVANCED(R.string.nav_advanced), ABOUT(R.string.nav_about)
}

enum class Page(val title: Int) { LANGUAGES(R.string.preferred_languages), WORDS(R.string.custom_words), BENCHMARK(R.string.bench_title) }

/** What every screen needs. */
class Ui(val app: HandyApp, val snackbar: SnackbarHostState, val open: (Page) -> Unit) {
    fun say(text: String) {
        app.scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            snackbar.showSnackbar(text)
        }
    }
}

@Composable
fun HandyUi(app: HandyApp) {
    val settings by app.settings.flow.collectAsStateWithLifecycle()
    val dark = isDark(settings.theme)
    val activity = LocalActivity.current!!
    val view = LocalView.current
    SideEffect {
        WindowCompat.getInsetsController(activity.window, view).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
    }
    HandyTheme(dark) {
        Box(Modifier.fillMaxSize().background(colors.background)) {
            if (settings.onboardingCompleted) Main(app) else Onboarding(app)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Main(app: HandyApp) {
    var section by rememberSaveable { mutableStateOf(Section.GENERAL) }
    var page by rememberSaveable { mutableStateOf<Page?>(null) }
    val snackbar = remember { SnackbarHostState() }
    val ui = remember { Ui(app, snackbar) { page = it } }
    val resources = LocalResources.current
    val bubbleOn by HandyAccessibilityService.connected.collectAsStateWithLifecycle()

    // The bubble shows its own notices; without it they belong here.
    LaunchedEffect(bubbleOn, resources) {
        if (!bubbleOn) app.dictation.notices.collect { ui.say(resources.getString(it.text)) }
    }
    BackHandler(page != null) { page = null }
    BackHandler(page == null && section != Section.GENERAL) { section = Section.GENERAL }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 700.dp
        Row(Modifier.fillMaxSize()) {
            if (wide) {
                // Desktop Handy's sidebar.
                Column(Modifier.fillMaxHeight().safeDrawingPadding().padding(8.dp).width(152.dp).verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                    HandyLogo(Modifier.padding(16.dp))
                    for (item in Section.entries) {
                        NavItem(item, section == item, Modifier.fillMaxWidth(), stacked = false) {
                            page = null
                            section = item
                        }
                    }
                }
                VerticalDivider(color = colors.line)
            }
            Column(Modifier.weight(1f).fillMaxHeight()) {
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    val current = page
                    if (current != null) SubPage(ui, current) { page = null } else SectionPage(ui, section, showLogo = !wide)
                }
                // Out of the way while typing.
                if (!wide && page == null && !WindowInsets.isImeVisible) {
                    Divider()
                    Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 6.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        for (item in Section.entries) NavItem(item, section == item, Modifier.weight(1f), stacked = true) { section = item }
                    }
                }
            }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = if (wide) 8.dp else 72.dp)) {
            Snackbar(it, containerColor = colors.text, contentColor = colors.background, shape = RoundedCornerShape(12.dp))
        }
    }
}

@Composable
private fun NavItem(section: Section, active: Boolean, modifier: Modifier, stacked: Boolean, onClick: () -> Unit) {
    val icon: Painter = when (section) {
        Section.GENERAL -> painterResource(R.drawable.hand)
        Section.HISTORY -> rememberVectorPainter(Icons.Rounded.History)
        Section.MODELS -> rememberVectorPainter(Icons.Rounded.Memory)
        Section.ADVANCED -> rememberVectorPainter(Icons.Rounded.Settings)
        Section.ABOUT -> rememberVectorPainter(Icons.Rounded.Info)
    }
    val label = stringResource(section.label)
    // Text on the pink pill stays dark in both themes.
    val ink = if (active) Color(0xFF0F0F0F) else colors.ink2
    val base = modifier.clip(RoundedCornerShape(10.dp)).background(if (active) colors.pink.copy(alpha = 0.8f) else Color.Transparent)
        .clickable(role = Role.Tab, onClick = onClick).semantics { selected = active }
    if (stacked) {
        Column(base.padding(vertical = 7.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(icon, null, Modifier.size(22.dp), tint = ink)
            Text(label, style = Type.group.copy(letterSpacing = androidx.compose.ui.unit.TextUnit.Unspecified), color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    } else {
        Row(base.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, Modifier.size(22.dp), tint = ink)
            Text(label, style = Type.label, color = ink, maxLines = 1, modifier = Modifier.padding(start = 10.dp))
        }
    }
}

@Composable
private fun SectionPage(ui: Ui, section: Section, showLogo: Boolean) {
    // Each section keeps its own scroll position.
    androidx.compose.runtime.key(section) {
        if (section == Section.HISTORY) {
            Column(Modifier.fillMaxSize().statusBarsPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
                if (showLogo) HandyLogo(Modifier.padding(top = 12.dp, bottom = 12.dp))
                HistoryScreen(ui)
            }
        } else {
            Scroller {
                if (showLogo) HandyLogo(Modifier.padding(top = 12.dp).align(Alignment.CenterHorizontally))
                when (section) {
                    Section.GENERAL -> GeneralScreen(ui)
                    Section.MODELS -> ModelsScreen(ui)
                    Section.ADVANCED -> AdvancedScreen(ui)
                    else -> AboutScreen(ui)
                }
            }
        }
    }
}

@Composable
private fun Scroller(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Box(Modifier.fillMaxSize().statusBarsPadding().imePadding().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp), content = content,
        )
    }
}

@Composable
private fun SubPage(ui: Ui, page: Page, onBack: () -> Unit) {
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            SmallIcon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.back), colors.text, onClick = onBack)
            Text(stringResource(page.title), style = Type.heading, color = colors.text, modifier = Modifier.padding(start = 4.dp))
        }
        when (page) {
            Page.LANGUAGES -> LanguagesPage(ui)
            Page.WORDS -> WordsPage(ui)
            Page.BENCHMARK -> BenchmarkPage(ui)
        }
    }
}
