package sh.haven.feature.sftp.attach

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Keep the same byte/phase feedback visible after Files returns to Terminal. */
@Composable
fun AttachUploadProgress(progress: TerminalAttachCoordinator.Progress) {
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth()) {
        if (progress.totalBytes > 0 && progress.stage == TerminalAttachCoordinator.Stage.UPLOADING) {
            LinearProgressIndicator(progress = { uploadPercent(progress) / 100f }, modifier = Modifier.fillMaxWidth())
        } else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        Text(uploadTitle(context, progress), style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
        Text(uploadDetails(context, progress), style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp))
    }
}
