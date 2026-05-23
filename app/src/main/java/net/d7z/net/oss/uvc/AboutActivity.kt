package net.d7z.net.oss.uvc

import android.content.Intent
import android.content.res.Resources
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.d7z.net.oss.uvc.ui.screen.AboutNoticePayloads
import net.d7z.net.oss.uvc.ui.screen.AboutScreen
import net.d7z.net.oss.uvc.ui.theme.CameraComposeTheme
import java.util.zip.GZIPInputStream

class AboutActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            CameraComposeTheme {
                AboutRoute(
                    onBack = ::finish,
                    onOpenRepository = { openExternalUrl(getString(R.string.about_project_repository_url)) },
                    onOpenNotice = { title, text, sourceUrl, noticeType ->
                        startActivity(
                            NoticeTextActivity.createIntent(
                                context = this,
                                title = title,
                                noticeText = text,
                                sourceUrl = sourceUrl,
                                noticeType = noticeType
                            )
                        )
                    }
                )
            }
        }
    }

    private fun openExternalUrl(url: String) {
        startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
    }
}

@Composable
private fun AboutRoute(
    onBack: () -> Unit,
    onOpenRepository: () -> Unit,
    onOpenNotice: (title: String, text: String, sourceUrl: String, noticeType: String) -> Unit
) {
    val resources = LocalResources.current
    val payloads by produceState<AboutNoticePayloads?>(initialValue = null, resources) {
        value = withContext(Dispatchers.IO) {
            AboutNoticePayloads(
                projectLicenseText = resources.readCompressedRawText(R.raw.project_license),
                libusbNoticeText = resources.readCompressedRawText(R.raw.libusb_notice),
                libuvcLicenseText = resources.readCompressedRawText(R.raw.libuvc_license)
            )
        }
    }
    val projectLicenseTitle = stringResource(R.string.about_notice_project_license_title)
    val projectRepositoryUrl = stringResource(R.string.about_project_repository_url)
    val projectNoticeType = stringResource(R.string.about_notice_type_project)

    AboutScreen(
        noticePayloads = payloads,
        onBack = onBack,
        onOpenRepository = onOpenRepository,
        onOpenProjectLicense = {
            payloads?.let {
                onOpenNotice(
                    projectLicenseTitle,
                    it.projectLicenseText,
                    projectRepositoryUrl,
                    projectNoticeType
                )
            }
        },
        onOpenLibraryLicense = onOpenNotice
    )
}

private fun Resources.readCompressedRawText(resId: Int): String {
    return openRawResource(resId).use { input ->
        GZIPInputStream(input).bufferedReader().use { it.readText() }
    }
}
