package dev.arcshell.data

import android.content.Context
import androidx.room.*
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

@Entity(tableName = "games")
data class GameEntity(
    @PrimaryKey val id: String, val title: String, val platform: String,
    val description: String = "", val coverUrl: String = "", val localPath: String = "",
    val downloadUrl: String = "", val sha256: String = "", val fileSizeBytes: Long = 0,
    val runnerType: String = "AUTO", val lastPlayed: Long = 0, val totalPlaySeconds: Long = 0
)

@Entity(tableName = "feeds")
data class FeedEntity(@PrimaryKey(autoGenerate = true) val id: Long = 0, val name: String, val url: String, val lastSynced: Long = 0)

@Dao interface GameDao {
    @Query("SELECT * FROM games ORDER BY title") fun observeAll(): Flow<List<GameEntity>>
    @Query("SELECT * FROM games WHERE id = :id LIMIT 1") suspend fun find(id: String): GameEntity?
    @Query("DELETE FROM games WHERE id = :id") suspend fun remove(id: String)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun put(game: GameEntity)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putAll(games: List<GameEntity>)
}

@Dao interface FeedDao {
    @Query("SELECT * FROM feeds ORDER BY name") fun observeAll(): Flow<List<FeedEntity>>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun put(feed: FeedEntity): Long
    @Query("DELETE FROM feeds WHERE id = :id") suspend fun remove(id: Long)
    @Query("UPDATE feeds SET lastSynced = :time WHERE id = :id") suspend fun synced(id: Long, time: Long)
    @Query("UPDATE feeds SET lastSynced = :time WHERE url = :url") suspend fun syncedUrl(url: String, time: Long)
}

@Database(entities = [GameEntity::class, FeedEntity::class], version = 1, exportSchema = true)
abstract class LocalStore : RoomDatabase() {
    abstract fun games(): GameDao
    abstract fun feeds(): FeedDao
    companion object { @Volatile private var instance: LocalStore? = null
        fun get(context: Context): LocalStore = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(context.applicationContext, LocalStore::class.java, "arcshell.db").build().also { instance = it }
        }
    }
}

private val Context.settingsStore by preferencesDataStore(name = "settings")
class AppSettings(context: Context) {
    private val store = context.settingsStore
    fun romRoot(): Flow<String> = store.data.map { it[stringPreferencesKey("rom_root")] ?: "" }
    suspend fun setRomRoot(path: String) { store.edit { it[stringPreferencesKey("rom_root")] = path } }
    fun xboxFrameGenerationDefault(): Flow<Boolean> = store.data.map { it[booleanPreferencesKey("xbox_frame_generation_default")] ?: false }
    suspend fun setXboxFrameGenerationDefault(enabled: Boolean) {
        store.edit { it[booleanPreferencesKey("xbox_frame_generation_default")] = enabled }
    }
    fun xboxForceDoublePresentDefault(): Flow<Boolean> = store.data.map { it[booleanPreferencesKey("xbox_force_double_present_default")] ?: false }
    suspend fun setXboxForceDoublePresentDefault(enabled: Boolean) {
        store.edit { it[booleanPreferencesKey("xbox_force_double_present_default")] = enabled }
    }
    fun ps2FrameInterpolationDefault(): Flow<Boolean> = store.data.map { it[booleanPreferencesKey("ps2_frame_interpolation_default")] ?: false }
    suspend fun setPs2FrameInterpolationDefault(enabled: Boolean) {
        store.edit { it[booleanPreferencesKey("ps2_frame_interpolation_default")] = enabled }
    }
    fun ps2ForceDoublePresentDefault(): Flow<Boolean> = store.data.map { it[booleanPreferencesKey("ps2_force_double_present_default")] ?: false }
    suspend fun setPs2ForceDoublePresentDefault(enabled: Boolean) {
        store.edit { it[booleanPreferencesKey("ps2_force_double_present_default")] = enabled }
    }
    fun xboxFrameGenerationPreset(): Flow<Int> = store.data.map { (it[intPreferencesKey("xbox_frame_generation_preset")] ?: 2).coerceIn(0, 2) }
    suspend fun setXboxFrameGenerationPreset(preset: Int) {
        store.edit { it[intPreferencesKey("xbox_frame_generation_preset")] = preset.coerceIn(0, 2) }
    }
    fun xboxFrameGenerationFlowScale(): Flow<Float> = store.data.map { (it[floatPreferencesKey("xbox_frame_generation_flow_scale")] ?: 1.0f).coerceIn(0.5f, 1.5f) }
    suspend fun setXboxFrameGenerationFlowScale(scale: Float) {
        store.edit { it[floatPreferencesKey("xbox_frame_generation_flow_scale")] = scale.coerceIn(0.5f, 1.5f) }
    }
    fun xboxFrameGenerationForGame(gameId: String): Flow<Boolean?> = store.data.map {
        it[booleanPreferencesKey("xbox_frame_generation_game_$gameId")]
    }
    suspend fun setXboxFrameGenerationForGame(gameId: String, enabled: Boolean) {
        store.edit { it[booleanPreferencesKey("xbox_frame_generation_game_$gameId")] = enabled }
    }
    suspend fun setDefaultRunner(platform: String, runner: String) { store.edit { it[stringPreferencesKey("runner_$platform")] = runner } }
    fun runner(platform: String): Flow<String> = store.data.map { it[stringPreferencesKey("runner_$platform")] ?: "AUTO" }
}



