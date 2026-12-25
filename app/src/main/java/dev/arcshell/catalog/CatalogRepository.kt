package dev.arcshell.catalog

import com.google.gson.Gson
import dev.arcshell.data.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

data class CatalogManifest(val name: String = "Custom feed", val games: List<CatalogGame> = emptyList())
data class CatalogGame(val id: String = "", val title: String = "", val platform: String = "", val description: String = "", val coverUrl: String = "", val downloadUrl: String = "", val sha256: String = "", val fileSizeBytes: Long = 0)

class CatalogRepository(private val dao: GameDao, private val settings: AppSettings? = null) {
    private val client = OkHttpClient.Builder().callTimeout(45, TimeUnit.SECONDS).build()
    suspend fun refresh(url: String): Int = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url).build()
        val body = client.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "Feed returned HTTP ${response.code}" }
            response.body?.string() ?: error("Feed was empty")
        }
        val manifest = Gson().fromJson(body, CatalogManifest::class.java)
        val games = manifest.games.filter { it.id.isNotBlank() && it.title.isNotBlank() }.map { remote ->
            val old = dao.find(remote.id)
            GameEntity(remote.id, remote.title, remote.platform, remote.description, remote.coverUrl,
                old?.localPath.orEmpty(), remote.downloadUrl, remote.sha256, remote.fileSizeBytes,
                old?.runnerType?.takeIf { it != "AUTO" } ?: settings?.runner(if (remote.platform == "GameCube" || remote.platform == "Wii") "GameCube / Wii" else remote.platform)?.first() ?: "AUTO", old?.lastPlayed ?: 0L, old?.totalPlaySeconds ?: 0L)
        }
        dao.putAll(games)
        games.size
    }
}


