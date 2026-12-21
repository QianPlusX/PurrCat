package com.galiais.agent.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.Decision
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.PendingRequest
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.engine.parseRecommendedLabel
import com.galiais.agent.ui.ds.SolMotionTokens

val LocalAsyncQuestionAnswer = compositionLocalOf<((String, Map<String, List<String>>) -> Unit)?> { null }

internal fun TimelineItem.AgentMessage.hasPendingAsyncQuestion(): Boolean =
    questions.isNotEmpty() && questionAnswers == null

@Composable
internal fun AsyncQuestionCard(item: TimelineItem.AgentMessage) {
    val pending = item.hasPendingAsyncQuestion()
    val skipped = item.questionAnswers?.isEmpty() == true
    val tint = when {
        pending -> G.accent
        skipped -> G.inkMuted
        else -> G.success
    }
    val motion = if (LocalReducedMotion.current) Modifier else
        Modifier.animateContentSize(tween(SolMotionTokens.EXPAND_MS, easing = GaliaisMotion.NavEasing))
    val submit = LocalAsyncQuestionAnswer.current
    val request = remember(item.id, item.questions) {
        PendingRequest.UserInput(EngineKind.CODEX, item.id, null, item.questions, protocol = "codex_async")
    }
    Surface(Modifier.fillMaxWidth().testTag("async-question-${item.id}"), shape = D.shape(14.dp),
        color = G.surface, border = BorderStroke(D.borderWidth, if (pending) tint.copy(alpha = 0.4f) else G.border)) {
        Column(motion.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                SolIcon(when {
                    item.questionSubmitting -> GaliaisIcons.Clock
                    pending -> GaliaisIcons.ListCheck
                    skipped -> GaliaisIcons.MinusCircle
                    else -> GaliaisIcons.CheckCircle
                }, contentDescription = null, tint = tint, modifier = Modifier.size(16.dp))
                Text(when {
                    item.questionSubmitting -> "正在提交"
                    pending -> "需要你的回答"
                    skipped -> "已跳过提问"
                    else -> "已提交回答"
                }, style = SolTheme.typography.labelLarge, color = tint)
            }
            if (pending && submit != null) {
                QuestionForm(request, onDecision = { decision ->
                    if (decision is Decision.Answers) submit(item.id, decision.values)
                }, enabled = !item.questionSubmitting)
            } else {
                var expanded by rememberSaveable(item.id) { mutableStateOf(false) }
                val compact = !pending && item.questions.size > 2
                val visible = if (compact && !expanded) item.questions.take(1) else item.questions
                visible.forEach { question ->
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(questionInline(question.text), style = SolTheme.typography.bodyMedium, color = G.ink)
                        val answers = item.questionAnswers?.get(question.id).orEmpty()
                        if (answers.isNotEmpty()) Surface(
                            Modifier.fillMaxWidth(), shape = D.shape(10.dp), color = G.accentContainer.copy(alpha = 0.55f),
                        ) {
                            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                for (answer in if (question.secret) listOf("回答已隐藏") else answers) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                                        SolIcon(GaliaisIcons.Check, contentDescription = null, tint = G.accent,
                                            modifier = Modifier.padding(top = 2.dp).size(15.dp))
                                        val label = if (answer in question.options) questionInline(parseRecommendedLabel(answer).first)
                                            else androidx.compose.ui.text.AnnotatedString(answer)
                                        Text(label, style = SolTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = G.ink)
                                    }
                                }
                            }
                        } else if (pending) question.options.forEach {
                            Text(questionInline(it), style = SolTheme.typography.bodySmall, color = G.inkMuted)
                        }
                    }
                }
                if (compact) CompactActionButton(
                    if (expanded) "收起" else "展开其余 ${item.questions.size - 1} 项",
                    onClick = { expanded = !expanded }, ghost = true,
                )
            }
        }
    }
}
