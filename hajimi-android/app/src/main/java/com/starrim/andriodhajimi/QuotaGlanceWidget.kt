package com.starrim.andriodhajimi

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.action.ActionParameters
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.updateAll
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import com.starrim.andriodhajimi.feature.quota.QuotaRepository
import com.starrim.andriodhajimi.feature.quota.QuotaWidgetItem
import com.starrim.andriodhajimi.feature.quota.QuotaWidgetSummary
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class QuotaGlanceWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = QuotaGlanceWidget()
}

class RefreshQuotaWidgetAction : ActionCallback {
    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters,
    ) {
        val app = context.applicationContext as? HajimiApplication
        if (app != null) {
            app.quotaManager.refreshAll(force = true)
        }
        QuotaGlanceWidget().updateAll(context)
    }
}

class QuotaGlanceWidget : GlanceAppWidget() {

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val summary = QuotaRepository.readWidgetSummary(context)
        val openQuotaIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(MainActivity.EXTRA_INITIAL_TAB, 2)
        }

        provideContent {
            GlanceTheme {
                QuotaWidgetContent(
                    summary = summary,
                    openQuotaIntent = openQuotaIntent,
                )
            }
        }
    }
}

@Composable
private fun QuotaWidgetContent(
    summary: QuotaWidgetSummary,
    openQuotaIntent: Intent,
) {
    Column(
        modifier = GlanceModifier
            .fillMaxSize()
            .cornerRadius(22.dp)
            .background(GlanceTheme.colors.widgetBackground)
            .clickable(actionStartActivity(openQuotaIntent))
            .padding(14.dp),
    ) {
        // Header row: title + timestamp + one-tap refresh
        Row(
            modifier = GlanceModifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "AI 额度",
                style = TextStyle(
                    color = GlanceTheme.colors.onSurface,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                ),
            )
            Spacer(modifier = GlanceModifier.width(8.dp))
            Text(
                text = formatWidgetTime(summary.updatedAtMillis),
                style = TextStyle(
                    color = GlanceTheme.colors.onSurfaceVariant,
                    fontSize = 11.sp,
                ),
                modifier = GlanceModifier.defaultWeight(),
            )
            Text(
                text = "刷新",
                style = TextStyle(
                    color = GlanceTheme.colors.primary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                ),
                modifier = GlanceModifier
                    .cornerRadius(10.dp)
                    .background(GlanceTheme.colors.secondaryContainer)
                    .clickable(actionRunCallback<RefreshQuotaWidgetAction>())
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }

        Spacer(modifier = GlanceModifier.height(10.dp))

        if (summary.items.isEmpty()) {
            Column(
                modifier = GlanceModifier
                    .fillMaxWidth()
                    .defaultWeight(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = "尚未配置 AI 平台",
                    style = TextStyle(
                        color = GlanceTheme.colors.onSurface,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                )
                Spacer(modifier = GlanceModifier.height(4.dp))
                Text(
                    text = "点击添加 DeepSeek / OpenCode 额度",
                    style = TextStyle(
                        color = GlanceTheme.colors.onSurfaceVariant,
                        fontSize = 11.sp,
                    ),
                )
            }
        } else {
            Column(
                modifier = GlanceModifier
                    .fillMaxWidth()
                    .defaultWeight(),
            ) {
                summary.items.take(3).forEachIndexed { idx, item ->
                    if (idx > 0) {
                        Spacer(modifier = GlanceModifier.height(6.dp))
                    }
                    QuotaWidgetRow(item = item)
                }
            }
        }
    }
}

@Composable
private fun QuotaWidgetRow(item: QuotaWidgetItem) {
    Row(
        modifier = GlanceModifier
            .fillMaxWidth()
            .cornerRadius(12.dp)
            .background(
                if (item.isAlert) GlanceTheme.colors.errorContainer else GlanceTheme.colors.surfaceVariant,
            )
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = item.badge,
            style = TextStyle(
                color = if (item.isAlert) GlanceTheme.colors.onError else GlanceTheme.colors.onPrimary,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
            ),
            modifier = GlanceModifier
                .cornerRadius(8.dp)
                .background(if (item.isAlert) GlanceTheme.colors.error else GlanceTheme.colors.primary)
                .padding(horizontal = 6.dp, vertical = 2.dp),
        )
        Spacer(modifier = GlanceModifier.width(8.dp))
        Column(modifier = GlanceModifier.defaultWeight()) {
            Text(
                text = item.title,
                style = TextStyle(
                    color = GlanceTheme.colors.onSurface,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                ),
                maxLines = 1,
            )
            if (item.subline.isNotBlank()) {
                Text(
                    text = item.subline,
                    style = TextStyle(
                        color = GlanceTheme.colors.onSurfaceVariant,
                        fontSize = 10.sp,
                    ),
                    maxLines = 1,
                )
            }
        }
        Spacer(modifier = GlanceModifier.width(6.dp))
        Text(
            text = item.headline,
            style = TextStyle(
                color = if (item.isAlert) GlanceTheme.colors.error else GlanceTheme.colors.primary,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
            ),
            maxLines = 1,
        )
    }
}

private fun formatWidgetTime(updatedAtMillis: Long): String {
    if (updatedAtMillis <= 0L) return "未同步"
    return SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(updatedAtMillis))
}
