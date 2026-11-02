package com.yinyue.player.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import com.yinyue.player.data.db.entity.MusicEntity
import com.yinyue.player.data.db.entity.PlayRecord
import com.yinyue.player.data.db.entity.Playlist
import com.yinyue.player.data.db.entity.PlaylistMusicRef
import com.yinyue.player.data.db.entity.SearchCacheEntity
import com.yinyue.player.data.db.entity.SearchHistory
import com.yinyue.player.data.db.entity.UserScriptEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface SearchCacheDao {
    @Query("SELECT * FROM search_cache WHERE cacheKey = :cacheKey AND expireAt > :now LIMIT 1")
    suspend fun getValid(cacheKey: String, now: Long): SearchCacheEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(entity: SearchCacheEntity)

    @Query("DELETE FROM search_cache WHERE expireAt <= :now")
    suspend fun purgeExpired(now: Long)

    @Query("DELETE FROM search_cache")
    suspend fun clear()
}

@Dao
interface PlaylistDao {
    @Insert
    suspend fun insert(playlist: Playlist): Long

    @Query("UPDATE playlist SET name = :name WHERE id = :id")
    suspend fun rename(id: Long, name: String)

    @Query("DELETE FROM playlist WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("SELECT * FROM playlist ORDER BY sortOrder ASC, createdAt DESC")
    fun all(): Flow<List<Playlist>>

    @Query("SELECT * FROM playlist ORDER BY sortOrder ASC, createdAt DESC")
    suspend fun allOnce(): List<Playlist>

    @Query("SELECT * FROM playlist WHERE id = :id")
    suspend fun findById(id: Long): Playlist?

    @Query("SELECT COUNT(*) FROM playlist_music_ref WHERE playlistId = :playlistId")
    suspend fun songCount(playlistId: Long): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun addSong(ref: PlaylistMusicRef)

    @Query("DELETE FROM playlist_music_ref WHERE playlistId = :playlistId AND musicId = :musicId")
    suspend fun removeSong(playlistId: Long, musicId: Long)

    @Query("DELETE FROM playlist_music_ref WHERE playlistId = :playlistId")
    suspend fun clearSongs(playlistId: Long)

    @Query(
        "SELECT music_entity.* FROM music_entity " +
            "INNER JOIN playlist_music_ref ON music_entity.id = playlist_music_ref.musicId " +
            "WHERE playlist_music_ref.playlistId = :playlistId " +
            "ORDER BY playlist_music_ref.position ASC",
    )
    suspend fun songsOf(playlistId: Long): List<MusicEntity>

    @Query("SELECT * FROM playlist_music_ref WHERE playlistId = :playlistId ORDER BY position ASC")
    suspend fun refsOf(playlistId: Long): List<PlaylistMusicRef>

    @Update
    suspend fun updateRefs(refs: List<PlaylistMusicRef>)

    @Query("SELECT COALESCE(MAX(position), -1) + 1 FROM playlist_music_ref WHERE playlistId = :playlistId")
    suspend fun nextPosition(playlistId: Long): Int
}

@Dao
interface UserScriptDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(script: UserScriptEntity)

    // 文本列显式 CAST(TEXT)：历史数据里个别列被以 BLOB 类型写入（导入脚本带异常字节），
    // CursorWindow.getString 遇 BLOB 直接抛 SQLiteException → 启动闪退
    // （用户报告"反复开/后台再开闪退 2 次"，crash_last.txt 实证，2026-10-31）。
    // CAST 在 SQL 层完成转换，Cursor 拿到的已是 TEXT。
    companion object {
        const val SCRIPT_COLUMNS =
            "id, CAST(name AS TEXT) AS name, CAST(description AS TEXT) AS description, " +
                "CAST(author AS TEXT) AS author, CAST(homepage AS TEXT) AS homepage, " +
                "CAST(version AS TEXT) AS version, CAST(scriptText AS TEXT) AS scriptText, " +
                "enabled, priority, createdAt, lastTestAt, lastTestOk, allowShowUpdateAlert, " +
                "CAST(sourceUrl AS TEXT) AS sourceUrl, CAST(reportedUpdateJson AS TEXT) AS reportedUpdateJson"

        /**
         * 列表用的**轻量列**：不含 scriptText（脚本全文，单条可到数百 KB~MB 级）。
         * v0.13.49 事故：all()/allOnce() 全量带 scriptText，某条大脚本行装不进
         * CursorWindow（默认 2MB）→ "Couldn't read row 2, col 0" → 音源管理页/启动
         * 主线程崩溃（crash_last.txt 实证 0.13.49 OPPO）。列表消费方（卡片展示、快照、
         * 去重）都只需要元数据；**脚本全文只在单条 findById 读取**。
         */
        const val SCRIPT_META_COLUMNS =
            "id, CAST(name AS TEXT) AS name, CAST(description AS TEXT) AS description, " +
                "CAST(author AS TEXT) AS author, CAST(homepage AS TEXT) AS homepage, " +
                "CAST(version AS TEXT) AS version, '' AS scriptText, " +
                "enabled, priority, createdAt, lastTestAt, lastTestOk, allowShowUpdateAlert, " +
                "CAST(sourceUrl AS TEXT) AS sourceUrl, CAST(reportedUpdateJson AS TEXT) AS reportedUpdateJson"
    }

    @Query("SELECT $SCRIPT_META_COLUMNS FROM user_script ORDER BY priority DESC, createdAt DESC")
    fun all(): Flow<List<UserScriptEntity>>

    @Query("SELECT $SCRIPT_META_COLUMNS FROM user_script ORDER BY priority DESC, createdAt DESC")
    suspend fun allOnce(): List<UserScriptEntity>

    @Query("SELECT $SCRIPT_META_COLUMNS FROM user_script WHERE enabled = 1 ORDER BY priority DESC, createdAt DESC")
    suspend fun enabledScripts(): List<UserScriptEntity>

    @Query("SELECT $SCRIPT_META_COLUMNS FROM user_script WHERE id = :id")
    suspend fun findMetaById(id: String): UserScriptEntity?

    /** 脚本全文长度（SQL 层计算，不装 CursorWindow）——大行预检用 */
    @Query("SELECT LENGTH(scriptText) FROM user_script WHERE id = :id")
    suspend fun scriptTextLength(id: String): Long?

    @Query("SELECT $SCRIPT_COLUMNS FROM user_script WHERE id = :id")
    suspend fun findById(id: String): UserScriptEntity?

    @Query("UPDATE user_script SET enabled = :enabled WHERE id = :id")
    suspend fun setEnabled(id: String, enabled: Boolean)

    @Query("UPDATE user_script SET priority = :priority WHERE id = :id")
    suspend fun setPriority(id: String, priority: Int)

    @Query("UPDATE user_script SET lastTestAt = :ts, lastTestOk = :ok WHERE id = :id")
    suspend fun updateTestResult(id: String, ts: Long, ok: Boolean)

    @Query("UPDATE user_script SET allowShowUpdateAlert = :allow WHERE id = :id")
    suspend fun setAllowUpdateAlert(id: String, allow: Boolean)

    @Query("UPDATE user_script SET reportedUpdateJson = :json WHERE id = :id")
    suspend fun setReportedUpdate(id: String, json: String)

    /** 同名替换导入时刷新来源地址（新导入的 URL 覆盖旧来源，2026-11-01 去重改造） */
    @Query("UPDATE user_script SET sourceUrl = :url WHERE id = :id")
    suspend fun updateSourceUrl(id: String, url: String)

    /** 应用更新：替换脚本内容并刷新头注释解析出的元信息 */
    @Query(
        "UPDATE user_script SET scriptText = :text, name = :name, description = :description, " +
            "author = :author, homepage = :homepage, version = :version, " +
            "reportedUpdateJson = '' WHERE id = :id",
    )
    suspend fun applyScriptUpdate(
        id: String,
        text: String,
        name: String,
        description: String,
        author: String,
        homepage: String,
        version: String,
    )

    @Query("DELETE FROM user_script WHERE id = :id")
    suspend fun delete(id: String)
}

@Dao
interface PlayRecordDao {
    @Insert
    suspend fun record(record: PlayRecord)

    @Query(
        "SELECT music_entity.* FROM music_entity " +
            "INNER JOIN play_record ON music_entity.id = play_record.musicId " +
            "GROUP BY music_entity.id ORDER BY MAX(play_record.playedAt) DESC LIMIT :limit",
    )
    suspend fun recent(limit: Int = 50): List<MusicEntity>
}

@Dao
interface SearchHistoryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(history: SearchHistory)

    @Query("SELECT * FROM search_history ORDER BY searchedAt DESC LIMIT :limit")
    suspend fun recent(limit: Int = 20): List<SearchHistory>

    @Query("DELETE FROM search_history WHERE keyword = :keyword")
    suspend fun delete(keyword: String)

    @Query("DELETE FROM search_history")
    suspend fun clear()
}
