package com.damien.mesfichiers

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/** Bandeau affiché sur l'accueil quand une nouvelle version est disponible. */
@Composable
fun UpdateBanner() {
    val rel = Updater.available ?: return
    val cs = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        shape = RoundedCornerShape(22.dp),
        color = cs.primaryContainer
    ) {
        Column(Modifier.padding(horizontal = 18.dp, vertical = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Mise à jour disponible", fontWeight = FontWeight.SemiBold, fontSize = 17.sp, color = cs.onPrimaryContainer)
                    Text("Version ${rel.version}", fontSize = 14.sp, color = cs.onPrimaryContainer)
                }
                Button(enabled = !Updater.busy, onClick = { scope.launch { Updater.downloadAndInstall() } }) {
                    Text(if (Updater.busy) "En cours…" else "Installer")
                }
            }
            if (Updater.busy) {
                Spacer(Modifier.height(10.dp))
                LinearProgressIndicator(progress = { Updater.progress }, modifier = Modifier.fillMaxWidth())
            }
            if (Updater.status.startsWith("✗")) {
                Spacer(Modifier.height(8.dp))
                Text(Updater.status, fontSize = 14.sp, color = cs.error)
            }
        }
    }
}

/** Réglage du jeton GitHub et vérification manuelle. */
@Composable
fun UpdateDialog(onDismiss: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var token by remember { mutableStateOf(Updater.token) }
    var show by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Mises à jour") },
        text = {
            Column {
                Text("Version installée : ${Updater.currentName}", fontSize = 15.sp)
                Spacer(Modifier.height(10.dp))
                Text(
                    "Le dépôt GitHub est privé : colle un jeton en lecture seule " +
                        "(GitHub › Settings › Developer settings › Fine-grained tokens, dépôt mes-fichiers, Contents : Read-only).",
                    fontSize = 13.sp,
                    color = cs.onSurfaceVariant
                )
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it },
                    label = { Text("Jeton GitHub") },
                    singleLine = true,
                    visualTransformation = if (show) androidx.compose.ui.text.input.VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = { TextButton(onClick = { show = !show }) { Text(if (show) "Masquer" else "Afficher") } },
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                )
                val msg = Updater.status
                if (msg.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(msg, fontSize = 14.sp, color = if (msg.startsWith("✗")) cs.error else cs.primary)
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !Updater.busy, onClick = {
                Updater.token = token
                scope.launch { Updater.check(manual = true) }
            }) { Text("Enregistrer et vérifier") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Fermer") } }
    )
}
