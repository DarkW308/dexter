package com.aistudio.dexter.data.repository

import com.aistudio.dexter.data.db.DexterDatabaseHelper
import net.zetetic.database.sqlcipher.SQLiteDatabase

abstract class BaseRepository(protected val dbHelper: DexterDatabaseHelper) {
    protected val readableDb: SQLiteDatabase
        get() = dbHelper.readableDatabase

    protected val writableDb: SQLiteDatabase
        get() = dbHelper.writableDatabase
}
