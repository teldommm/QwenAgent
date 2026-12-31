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
        @Query("SELECT checkpoint FROM Entry WHERE checkpoint = taskId ORDER BY rowid DESC LIMIT 3")
        java.util.List<String> retained();
        @Query("UPDATE Entry SET checkpoint = NULL WHERE checkpoint IS NOT NULL AND taskId NOT IN " +
               "(SELECT taskId FROM Entry WHERE checkpoint = taskId ORDER BY rowid DESC LIMIT 3)")
        void expire();
        @Query("UPDATE Entry SET sessionId = NULL WHERE sessionId = :id")
        void forget(String id);
        @Query("SELECT paths FROM Entry WHERE paths IS NOT NULL AND paths != '' AND rowid > " +
               "(SELECT MAX(rowid) FROM Entry WHERE sessionId = :id) ORDER BY rowid DESC LIMIT 40")
        java.util.List<String> since(String id);
        @Query("SELECT * FROM Entry WHERE sessionId = :id ORDER BY rowid DESC LIMIT 1")
        Entry latest(String id);
        @Query("SELECT * FROM Entry WHERE status != 'pending' AND (paths != '' OR status = 'unknown' OR status = 'conflicts') ORDER BY rowid DESC LIMIT 20")
        java.util.List<Entry> history();
        @Query("SELECT sessionId FROM Entry WHERE sessionId IS NOT NULL GROUP BY sessionId ORDER BY MAX(started) DESC")
        java.util.List<String> sessions();
    }
    public abstract Entries entries();
}
