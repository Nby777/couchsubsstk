// SPDX-License-Identifier: AGPL-3.0-only
// Geliştirici imzası: ana ekranın, Profil'in ve Ayarlar'ın en altında. Orijinal logo ve bağlantı kaldırıldı; yalnız
// "Geliştirici" yazısı ve altında "ST Studio" gösterilir.
package com.couchsubs.mobile.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import com.couchsubs.mobile.R

@Composable
fun DeveloperSignature() {
    val label = stringResource(R.string.developer_a11y)
    Column(
        Modifier.fillMaxWidth().padding(top = Tokens.Space.screen).clearAndSetSemantics { contentDescription = label },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Tokens.Space.hair),
    ) {
        Text(stringResource(R.string.developer_label), style = Tokens.Type.caption, color = Tokens.Color.secondary)
        Text("ST Studio", style = Tokens.Type.body, color = Tokens.Color.text)
    }
}
