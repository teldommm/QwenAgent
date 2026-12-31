package com.mobiinfer.demo;

import androidx.annotation.NonNull;
import androidx.room.*;

@Database(entities = TaskJournal.Entry.class, version = 1, exportSchema = false)
public abstract class TaskJournal extends RoomDatabase {
    @Entity
    public static class Entry {
        @PrimaryKey @NonNull public String taskId = "";
        public String operationId, sessionId, cwd, checkpoint, status, result, paths;
        public long started, finished;
        public int boot;
    }
    @Dao
    public interface Entries {
        @Insert void begin(Entry row);
        @Update void update(Entry row);
        @Query("SELECT * FROM Entry ORDER BY rowid DESC LIMIT 1")
        Entry last();
        @Query("SELECT * FROM Entry WHERE checkpoint IS NOT NULL ORDER BY rowid DESC LIMIT 1")
        Entry lastChange();
        @Query("SELECT paths FROM Entry WHERE paths IS NOT NULL AND paths != '' AND rowid > " +
               "(SELECT MAX(rowid) FROM Entry WHERE sessionId = :id) ORDER BY rowid DESC LIMIT 40")
        java.util.List<String> since(String id);
        @Query("SELECT * FROM Entry WHERE sessionId = :id ORDER BY rowid DESC LIMIT 1")
        Entry latest(String id);
        @Query("SELECT * FROM Entry WHERE paths IS NOT NULL AND paths != '' ORDER BY rowid DESC LIMIT 20")
        java.util.List<Entry> history();
        @Query("SELECT sessionId FROM Entry WHERE sessionId IS NOT NULL GROUP BY sessionId ORDER BY MAX(started) DESC")
        java.util.List<String> sessions();
    }
    public abstract Entries entries();
}
