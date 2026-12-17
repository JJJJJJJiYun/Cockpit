package io.github.hypercar.ui.screens

import android.os.SystemClock
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.hypercar.BuildConfig
import io.github.hypercar.R
import io.github.hypercar.settings.SettingsStore
import io.github.hypercar.ui.components.GlassPanel
import io.github.hypercar.ui.components.InfoRow
import io.github.hypercar.ui.components.LocalFloatingNavBarClearance
import io.github.hypercar.ui.components.LocalFloatingTopBarClearance
import io.github.hypercar.ui.components.SectionLabel
import io.github.hypercar.ui.theme.LocalAppPalette
import io.github.hypercar.ui.theme.TextPrimary
import io.github.hypercar.ui.theme.TextSecondary

/**
 * 「关于」页（纯净离线专属版）：仅展示应用版本、核心架构与专属适配信息。
 */
@Composable
fun AboutScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val palette = LocalAppPalette.current
    var versionTaps by remember { mutableIntStateOf(0) }
    var lastVersionTap by remember { mutableLongStateOf(0L) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Spacer(modifier = Modifier.height(8.dp + LocalFloatingTopBarClearance.current))
        // ---- 品牌头 ----
        GlassPanel(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(18.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(64.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(colorResource(R.color.ic_launcher_background))
                        .border(1.dp, palette.outline, RoundedCornerShape(16.dp)),
                ) {
                    Image(
                        painter = painterResource(R.drawable.ic_launcher_glyph),
                        contentDescription = stringResource(R.string.phone_hypercar_logo),
                        modifier = Modifier
                            .fillMaxSize()
                            .scale(1.55f),
                    )
                }
                Spacer(modifier = Modifier.width(16.dp))
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = stringResource(R.string.app_name),
                        style = MaterialTheme.typography.headlineSmall,
                        color = TextPrimary,
                    )
                    Text(
                        text = stringResource(R.string.phone_about_summary),
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary,
                    )
                }
            }
        }

        // ---- 版本信息 ----
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionLabel(text = stringResource(R.string.phone_version))
            GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
                InfoRow(
                    label = stringResource(R.string.phone_installed_version_label),
                    value = BuildConfig.VERSION_NAME,
                )
                HorizontalDivider(color = palette.outline.copy(alpha = 0.6f))
                InfoRow(
                    label = "versionCode",
                    value = BuildConfig.VERSION_CODE.toString(),
                    emphasizeClick = false,
                ) {
                    if (!SettingsStore.developerMenuVisible) {
                        val now = SystemClock.uptimeMillis()
                        if (now - lastVersionTap > 2_000L) versionTaps = 0
                        lastVersionTap = now
                        if (++versionTaps == 10) {
                            versionTaps = 0
                            SettingsStore.showDeveloperMenu()
                            Toast.makeText(context, R.string.phone_developer_mode_enabled, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                HorizontalDivider(color = palette.outline.copy(alpha = 0.6f))
                InfoRow(
                    label = stringResource(R.string.phone_core),
                    value = "Rust · arm64-v8a",
                )
            }
        }

        // ---- 专属配置 ----
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionLabel(text = stringResource(R.string.phone_about_edition_section))
            GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
                InfoRow(
                    label = stringResource(R.string.phone_about_vehicle),
                    value = "BMW M2 · iDrive 8.5",
                )
                HorizontalDivider(color = palette.outline.copy(alpha = 0.6f))
                InfoRow(
                    label = stringResource(R.string.phone_about_channel),
                    value = "OPPO Car+ · ColorOS 17",
                )
                HorizontalDivider(color = palette.outline.copy(alpha = 0.6f))
                InfoRow(
                    label = stringResource(R.string.phone_about_distribution),
                    value = stringResource(R.string.phone_about_distribution_value),
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp + LocalFloatingNavBarClearance.current))
    }
}
