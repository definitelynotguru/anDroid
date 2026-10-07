package dev.parthd.android.signin

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import dev.parthd.android.R
import dev.parthd.android.auth.AuthState
import dev.parthd.android.ui.components.ButtonStyle
import dev.parthd.android.ui.components.FactoryButton
import dev.parthd.android.ui.components.FactoryTextField
import dev.parthd.android.ui.components.SectionLabel
import dev.parthd.android.ui.components.Spinner
import dev.parthd.android.ui.theme.FactoryTheme
import kotlinx.coroutines.delay
import java.util.Locale

@Composable
fun SignInScreen(
    state: AuthState,
    onSignInWithFactory: () -> Unit,
    onSubmitApiKey: (String) -> Unit,
    /** Returns false when no browser could open the address. */
    onOpenBrowser: (String) -> Boolean,
    onCancel: () -> Unit,
) {
    val colors = FactoryTheme.colors
    var enteringKey by rememberSaveable { mutableStateOf(false) }
    // Hoisted so a rejected key is still there to fix after the error comes back.
    val key = rememberTextFieldState()
    val step = step(state, enteringKey)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.page)
            .safeDrawingPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 32.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier.widthIn(max = 400.dp).fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            BasicText(
                text = stringResource(R.string.app_name),
                style = FactoryTheme.type.title.copy(color = colors.textPrimary, fontSize = 28.sp, lineHeight = 34.sp),
            )
            Spacer(Modifier.height(8.dp))
            BasicText(
                text = stringResource(R.string.signin_tagline),
                style = FactoryTheme.type.ui.copy(color = colors.textSecondary, textAlign = TextAlign.Center),
            )
            Spacer(Modifier.height(32.dp))
            AnimatedContent(
                targetState = step,
                transitionSpec = { fadeIn(tween(162)) togetherWith fadeOut(tween(126)) },
                label = "sign-in step",
            ) { shown ->
                when (shown) {
                    Step.Choose -> Choose(
                        error = (state as? AuthState.Error)?.message,
                        onSignInWithFactory = onSignInWithFactory,
                        onUseApiKey = { enteringKey = true },
                    )
                    Step.Key -> ApiKeyForm(
                        key = key,
                        error = (state as? AuthState.Error)?.message,
                        onSubmit = onSubmitApiKey,
                        onBack = {
                            enteringKey = false
                            onCancel()
                        },
                    )
                    Step.Working -> Working()
                    Step.Code -> (state as? AuthState.DeviceCode)?.let {
                        DeviceCodeStep(it, onOpenBrowser, onCancel)
                    } ?: Working()
                }
            }
        }
    }
    BackHandler(enabled = step != Step.Choose) {
        enteringKey = false
        onCancel()
    }
}

private enum class Step { Choose, Key, Working, Code }

private fun step(state: AuthState, enteringKey: Boolean) = when {
    state is AuthState.DeviceCode -> Step.Code
    state == AuthState.SigningIn -> Step.Working
    enteringKey -> Step.Key
    else -> Step.Choose
}

@Composable
private fun ErrorText(message: String?) {
    if (message == null) return
    BasicText(
        text = message,
        modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp),
        style = FactoryTheme.type.caption.copy(color = FactoryTheme.colors.errorText, textAlign = TextAlign.Center),
    )
}

@Composable
private fun Choose(error: String?, onSignInWithFactory: () -> Unit, onUseApiKey: () -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        ErrorText(error)
        FactoryButton(stringResource(R.string.signin_with_factory), onSignInWithFactory, Modifier.fillMaxWidth())
        FactoryButton(stringResource(R.string.signin_use_api_key), onUseApiKey, Modifier.fillMaxWidth(), style = ButtonStyle.Secondary)
    }
}

@Composable
private fun ApiKeyForm(key: TextFieldState, error: String?, onSubmit: (String) -> Unit, onBack: () -> Unit) {
    val submit = {
        if (key.text.isNotBlank()) onSubmit(key.text.toString())
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ErrorText(error)
        SectionLabel(stringResource(R.string.api_key_label))
        FactoryTextField(state = key, placeholder = "fk-...", secure = true, onDone = submit)
        BasicText(
            text = stringResource(R.string.api_key_hint),
            style = FactoryTheme.type.caption.copy(color = FactoryTheme.colors.textTertiary),
        )
        Spacer(Modifier.height(8.dp))
        FactoryButton(stringResource(R.string.api_key_continue), submit, Modifier.fillMaxWidth(), enabled = key.text.isNotBlank())
        FactoryButton(
            stringResource(R.string.back),
            {
                key.clearText()
                onBack()
            },
            Modifier.fillMaxWidth(),
            style = ButtonStyle.Text,
        )
    }
}

@Composable
private fun Working() {
    Row(
        modifier = Modifier.fillMaxWidth().height(96.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Spinner()
        BasicText(stringResource(R.string.signin_working), style = FactoryTheme.type.ui.copy(color = FactoryTheme.colors.textSecondary))
    }
}

@Composable
private fun DeviceCodeStep(code: AuthState.DeviceCode, onOpenBrowser: (String) -> Boolean, onCancel: () -> Unit) {
    val colors = FactoryTheme.colors
    var browserMissing by remember { mutableStateOf(false) }
    // Opening the browser at once matches `droid /login`; the button below reopens it.
    LaunchedEffect(code.userCode) { browserMissing = !onOpenBrowser(code.verificationUri) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(code.expiresAtMillis) {
        while (now < code.expiresAtMillis) {
            delay(1_000)
            now = System.currentTimeMillis()
        }
    }
    val remaining = ((code.expiresAtMillis - now) / 1000).coerceAtLeast(0)
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        SectionLabel(stringResource(R.string.signin_code_label))
        Spacer(Modifier.height(12.dp))
        val spokenCode = code.userCode.toList().joinToString(" ")
        BasicText(
            text = code.userCode,
            modifier = Modifier
                .border(1.dp, colors.borderInner, FactoryTheme.shapes.surface)
                .background(colors.surfaceRaised, FactoryTheme.shapes.surface)
                .padding(horizontal = 20.dp, vertical = 14.dp)
                .semantics { contentDescription = spokenCode },
            style = FactoryTheme.type.mono.copy(color = colors.textPrimary, fontSize = 28.sp, lineHeight = 34.sp, letterSpacing = 0.08.em),
        )
        Spacer(Modifier.height(16.dp))
        BasicText(
            text = if (browserMissing) {
                stringResource(R.string.signin_no_browser, code.verificationUri.substringBefore('?'))
            } else {
                stringResource(R.string.signin_code_body)
            },
            style = FactoryTheme.type.ui.copy(color = colors.textSecondary, textAlign = TextAlign.Center),
        )
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Spinner()
            BasicText(
                text = stringResource(R.string.signin_waiting) + "  ·  " +
                    stringResource(R.string.signin_expires_in, "%d:%02d".format(Locale.ROOT, remaining / 60, remaining % 60)),
                style = FactoryTheme.type.caption.copy(color = colors.textTertiary),
            )
        }
        Spacer(Modifier.height(24.dp))
        FactoryButton(
            stringResource(R.string.signin_open_browser),
            { browserMissing = !onOpenBrowser(code.verificationUri) },
            Modifier.fillMaxWidth(),
        )
        FactoryButton(stringResource(R.string.cancel), onCancel, Modifier.fillMaxWidth(), style = ButtonStyle.Text)
    }
}
