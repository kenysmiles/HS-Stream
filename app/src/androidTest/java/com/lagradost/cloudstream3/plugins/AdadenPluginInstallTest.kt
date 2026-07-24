package com.lagradost.cloudstream3.plugins

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.ui.settings.extensions.RepositoryData
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AdadenPluginInstallTest {
    @Test
    fun downloadsLoadsAndRegistersRealPlugin() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repository = RepositoryData(
            "Vietnamese Movie",
            RepositoryManager.VIETNAMESE_MOVIE_REPOSITORY_URL,
        )
        RepositoryManager.getRepositories()
        val wrapper = requireNotNull(RepositoryManager.getRepoPlugins(repository))
            .first { it.plugin.internalName == "PhimHDCProvider" }
        val file = PluginManager.getPluginPath(context, wrapper.plugin.internalName, repository.url)

        try {
            val installed = PluginManager.downloadPlugin(
                context,
                wrapper.plugin.url,
                wrapper.plugin.fileHash,
                wrapper.plugin.internalName,
                file,
                loadPlugin = true,
                expectedFileSize = wrapper.plugin.fileSize,
            )

            assertTrue(PluginManager.lastInstallFailure?.toString(), installed)
            assertTrue(APIHolder.allProviders.any { it.sourcePlugin == file.absolutePath })
        } finally {
            PluginManager.deletePlugin(file)
        }
    }
}
