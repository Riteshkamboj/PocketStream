package com.pocketstream.app.data.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class PocketStreamDbHelper(context: Context) : SQLiteOpenHelper(
    context,
    DATABASE_NAME,
    null,
    DATABASE_VERSION
) {
    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE media_folders (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                tree_uri TEXT NOT NULL UNIQUE,
                display_name TEXT NOT NULL,
                added_at_ms INTEGER NOT NULL,
                last_scanned_at_ms INTEGER NOT NULL DEFAULT 0,
                accessible INTEGER NOT NULL DEFAULT 1
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE media_items (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                uri TEXT NOT NULL UNIQUE,
                folder_uri TEXT NOT NULL,
                relative_path TEXT NOT NULL,
                file_name TEXT NOT NULL,
                title TEXT NOT NULL,
                media_type TEXT NOT NULL,
                series_name TEXT,
                season_number INTEGER,
                episode_number INTEGER,
                episode_title TEXT,
                release_year INTEGER,
                genre TEXT,
                mime_type TEXT NOT NULL,
                size_bytes INTEGER NOT NULL,
                last_modified_ms INTEGER NOT NULL,
                duration_ms INTEGER NOT NULL DEFAULT 0,
                width INTEGER NOT NULL DEFAULT 0,
                height INTEGER NOT NULL DEFAULT 0,
                video_codec TEXT,
                audio_codec TEXT,
                is_supported INTEGER NOT NULL DEFAULT 1,
                support_warning TEXT,
                is_duplicate INTEGER NOT NULL DEFAULT 0,
                duplicate_of_id INTEGER,
                is_favorite INTEGER NOT NULL DEFAULT 0,
                manual_override INTEGER NOT NULL DEFAULT 0,
                added_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )

        db.execSQL("CREATE INDEX idx_media_type ON media_items(media_type)")
        db.execSQL("CREATE INDEX idx_media_series ON media_items(series_name, season_number, episode_number)")
        db.execSQL("CREATE INDEX idx_media_folder ON media_items(folder_uri)")
        db.execSQL("CREATE INDEX idx_media_added ON media_items(added_at_ms DESC)")

        db.execSQL(
            """
            CREATE TABLE subtitle_tracks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                media_id INTEGER NOT NULL,
                uri TEXT NOT NULL,
                display_name TEXT NOT NULL,
                language TEXT NOT NULL,
                format TEXT NOT NULL,
                FOREIGN KEY(media_id) REFERENCES media_items(id) ON DELETE CASCADE,
                UNIQUE(media_id, uri)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_sub_media ON subtitle_tracks(media_id)")

        db.execSQL(
            """
            CREATE TABLE playback_history (
                media_id INTEGER NOT NULL,
                device_id TEXT NOT NULL,
                position_ms INTEGER NOT NULL DEFAULT 0,
                duration_ms INTEGER NOT NULL DEFAULT 0,
                watched INTEGER NOT NULL DEFAULT 0,
                last_played_at_ms INTEGER NOT NULL,
                PRIMARY KEY(media_id, device_id),
                FOREIGN KEY(media_id) REFERENCES media_items(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_history_played ON playback_history(last_played_at_ms DESC)")

        db.execSQL(
            """
            CREATE TABLE app_settings (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Future schema migrations go here cleanly
    }

    companion object {
        const val DATABASE_NAME = "pocketstream.db"
        const val DATABASE_VERSION = 1
    }
}
