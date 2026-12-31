package com.example.presentation.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.core.AppLanguage
import com.example.core.FormatUtils
import com.example.presentation.OnboardingUiState
import com.example.ui.theme.TabularMonoStyle

private enum class OnboardStep { WELCOME, CREATE, LOGIN, RECOVER, PAIR }

@Composable
fun OnboardingScreen(
    state: OnboardingUiState,
    currentLanguage: AppLanguage,
    onToggleLanguage: (AppLanguage) -> Unit,
    onGenerateBundle: (String) -> Unit,
    onConfirmCreate: () -> Unit,
    onSignIn: (String, String) -> Unit,
    onRecover: (String, String, String) -> Unit,
    onApprovePairToken: (String) -> Unit,
    onClearError: () -> Unit
) {
    var step by remember { mutableStateOf(OnboardStep.WELCOME) }
    val scroll = rememberScrollState()

    if (step != OnboardStep.WELCOME) {
        BackHandler {
            onClearError()
            step = OnboardStep.WELCOME
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding(),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 520.dp)
                .verticalScroll(scroll)
                .padding(horizontal = 20.dp, vertical = 16.dp)
        ) {
            // Top bar with optional Back & EN/বাংলা quick switcher
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (step != OnboardStep.WELCOME) {
                    IconButton(onClick = {
                        onClearError()
                        step = OnboardStep.WELCOME
                    }) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(R.string.onboard_back)
                        )
                    }
                } else {
                    Spacer(Modifier.size(48.dp))
                }
                TextButton(
                    onClick = {
                        onToggleLanguage(
                            if (currentLanguage == AppLanguage.ENGLISH) AppLanguage.BENGALI else AppLanguage.ENGLISH
                        )
                    },
                    modifier = Modifier.testTag("onboard_language_toggle")
                ) {
                    Icon(Icons.Rounded.Language, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (currentLanguage == AppLanguage.ENGLISH) "বাংলা" else "English")
                }
            }

            when (step) {
                OnboardStep.WELCOME -> WelcomeStep(
                    onCreate = { step = OnboardStep.CREATE },
                    onLogin = { step = OnboardStep.LOGIN },
                    onRecover = { step = OnboardStep.RECOVER },
                    onPair = { step = OnboardStep.PAIR }
                )

                OnboardStep.CREATE -> CreateAccountStep(
                    state = state,
                    onGenerate = onGenerateBundle,
                    onConfirm = onConfirmCreate
                )

                OnboardStep.LOGIN -> SecretLoginStep(
                    error = state.error,
                    onSubmit = onSignIn
                )

                OnboardStep.RECOVER -> RecoverStep(
                    error = state.error,
                    onSubmit = onRecover
                )

                OnboardStep.PAIR -> PairStep(
                    error = state.error,
                    onApprove = onApprovePairToken
                )
            }
        }
    }
}

@Composable
private fun WelcomeStep(
    onCreate: () -> Unit,
    onLogin: () -> Unit,
    onRecover: () -> Unit,
    onPair: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Image(
            painter = painterResource(R.drawable.ic_privatelink_fg_1798728589369),
            contentDescription = stringResource(R.string.app_name),
            modifier = Modifier
                .size(84.dp)
                .clip(RoundedCornerShape(22.dp))
        )
        Spacer(Modifier.height(20.dp))
        Text(
            text = stringResource(R.string.onboard_title),
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onBackground
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = stringResource(R.string.app_tagline),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(10.dp))
        Text(
            text = stringResource(R.string.onboard_subtitle),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 8.dp)
        )
        Spacer(Modifier.height(28.dp))

        // Restrained technical posture summary
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CryptoPostureLine("X25519 + Ed25519", "Key agreement & challenge-response auth")
                CryptoPostureLine("AES-256-GCM", "Encrypted Room DB & chunked DataChannel")
                CryptoPostureLine("STUN only", "Zero TURN relays · Zero cloud history")
            }
        }

        Spacer(Modifier.height(28.dp))
        Button(
            onClick = onCreate,
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
                .testTag("create_account_button"),
            shape = RoundedCornerShape(14.dp)
        ) {
            Icon(Icons.Outlined.Shield, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.onboard_create_account))
        }
        Spacer(Modifier.height(10.dp))
        OutlinedButton(
            onClick = onLogin,
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp)
                .testTag("secret_login_button"),
            shape = RoundedCornerShape(14.dp)
        ) {
            Icon(Icons.Outlined.Key, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.onboard_secret_login))
        }
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            TextButton(
                onClick = onRecover,
                modifier = Modifier
                    .weight(1f)
                    .testTag("recover_account_button")
            ) {
                Icon(Icons.Outlined.Restore, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.onboard_recover), maxLines = 1)
            }
            TextButton(
                onClick = onPair,
                modifier = Modifier
                    .weight(1f)
                    .testTag("qr_pair_button")
            ) {
                Icon(Icons.Outlined.QrCodeScanner, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.onboard_qr_pair), maxLines = 1)
            }
        }
    }
}

@Composable
private fun CryptoPostureLine(algo: String, detail: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = algo,
            style = TabularMonoStyle.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.primary
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = detail,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun CreateAccountStep(
    state: OnboardingUiState,
    onGenerate: (String) -> Unit,
    onConfirm: () -> Unit
) {
    val clipboard = LocalClipboardManager.current
    var name by remember { mutableStateOf("") }
    var acknowledged by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(
            text = stringResource(R.string.onboard_create_account),
            style = MaterialTheme.typography.headlineSmall
        )
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text(stringResource(R.string.onboard_display_name)) },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("onboard_name_input")
        )
        Button(
            onClick = { onGenerate(name) },
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp)
                .testTag("generate_id_button"),
            shape = RoundedCornerShape(14.dp)
        ) {
            Text(stringResource(R.string.onboard_generate_id))
        }

        state.error?.let {
            Text(text = it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }

        val bundle = state.pendingBundle
        if (bundle != null) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f))
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = stringResource(R.string.onboard_your_id),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = FormatUtils.formatContactId(bundle.contactId),
                        style = TabularMonoStyle.copy(
                            fontSize = MaterialTheme.typography.headlineSmall.fontSize,
                            fontWeight = FontWeight.Bold
                        ),
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
            }

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLowest,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = stringResource(R.string.onboard_save_secrets_title),
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold)
                    )
                    Text(
                        text = stringResource(R.string.onboard_save_secrets_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    SecretCopyRow(
                        label = stringResource(R.string.onboard_auth_secret),
                        value = bundle.authSecretHex,
                        onCopy = { clipboard.setText(AnnotatedString(bundle.authSecretHex)) }
                    )
                    SecretCopyRow(
                        label = stringResource(R.string.onboard_recovery_secret),
                        value = bundle.recoverySecretHex,
                        onCopy = { clipboard.setText(AnnotatedString(bundle.recoverySecretHex)) }
                    )
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = acknowledged,
                    onCheckedChange = { acknowledged = it },
                    modifier = Modifier.testTag("secrets_ack_checkbox")
                )
                Text(
                    text = stringResource(R.string.onboard_ack_checkbox),
                    style = MaterialTheme.typography.bodySmall
                )
            }

            Button(
                onClick = onConfirm,
                enabled = acknowledged && !state.isBusy,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .testTag("enter_privatelink_button"),
                shape = RoundedCornerShape(14.dp)
            ) {
                Text(stringResource(R.string.onboard_continue))
            }
        }
    }
}

@Composable
private fun SecretCopyRow(label: String, value: String, onCopy: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(text = label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .padding(start = 10.dp, end = 2.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = value.take(20) + "…" + value.takeLast(8),
                style = TabularMonoStyle,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = onCopy) {
                Icon(Icons.Rounded.ContentCopy, contentDescription = label, modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun SecretLoginStep(error: String?, onSubmit: (String, String) -> Unit) {
    var contactId by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.onboard_secret_login), style = MaterialTheme.typography.headlineSmall)
        OutlinedTextField(
            value = contactId,
            onValueChange = { contactId = it },
            label = { Text(stringResource(R.string.onboard_enter_contact_id)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = secret,
            onValueChange = { secret = it },
            label = { Text(stringResource(R.string.onboard_enter_auth_secret)) },
            modifier = Modifier.fillMaxWidth()
        )
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        Button(
            onClick = { onSubmit(contactId, secret) },
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp)
                .testTag("secret_login_submit"),
            shape = RoundedCornerShape(14.dp)
        ) {
            Text(stringResource(R.string.onboard_sign_in_submit))
        }
    }
}

@Composable
private fun RecoverStep(error: String?, onSubmit: (String, String, String) -> Unit) {
    var displayName by remember { mutableStateOf("") }
    var contactId by remember { mutableStateOf("") }
    var recoverySecret by remember { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.onboard_recover), style = MaterialTheme.typography.headlineSmall)
        OutlinedTextField(
            value = displayName,
            onValueChange = { displayName = it },
            label = { Text(stringResource(R.string.onboard_display_name)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = contactId,
            onValueChange = { contactId = it },
            label = { Text(stringResource(R.string.onboard_enter_contact_id)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = recoverySecret,
            onValueChange = { recoverySecret = it },
            label = { Text(stringResource(R.string.onboard_enter_recovery_secret)) },
            modifier = Modifier.fillMaxWidth()
        )
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        Button(
            onClick = { onSubmit(contactId, recoverySecret, displayName) },
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp)
                .testTag("recover_submit_button"),
            shape = RoundedCornerShape(14.dp)
        ) {
            Text(stringResource(R.string.onboard_recover_submit))
        }
    }
}

@Composable
private fun PairStep(error: String?, onApprove: (String) -> Unit) {
    var token by remember { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.onboard_qr_pair), style = MaterialTheme.typography.headlineSmall)
        Text(
            text = stringResource(R.string.qr_subtitle),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        OutlinedTextField(
            value = token,
            onValueChange = { token = it },
            label = { Text(stringResource(R.string.onboard_pair_token_label)) },
            modifier = Modifier.fillMaxWidth()
        )
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        Button(
            onClick = { onApprove(token) },
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp)
                .testTag("approve_pairing_button"),
            shape = RoundedCornerShape(14.dp)
        ) {
            Text(stringResource(R.string.onboard_approve_pair))
        }
    }
}
