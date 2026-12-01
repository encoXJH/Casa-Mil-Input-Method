package com.casamila.ime;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 项目独立的本地档案。每次写入均为 SQLite 事务，退出键盘或进程后仍保留原文。 */
public final class ProjectStore {
    public static final int MAX_TEXT_CHARS = 20000;
    public static final String MANUAL = "manual", CHAT = "chat";
    private static final Object LOCK = new Object();
    private static Helper helper;

    private ProjectStore() {}

    public static final class Project {
        public final String id, name;
        public final long createdAt, updatedAt, revision;

        private Project(Cursor c) {
            id = string(c, "id"); name = string(c, "name");
            createdAt = number(c, "created_at"); updatedAt = number(c, "updated_at");
            revision = number(c, "revision");
        }
    }

    public static final class Entry {
        public final String id, projectId, kind, name, text, analysis, status, error;
        public final long createdAt, contextRevision;
        /** 仅 addChat 返回已存在记录时为 true；同项目复制同一段不会重复入档。 */
        public final boolean duplicate;

        private Entry(Cursor c, boolean duplicate) {
            id = string(c, "id"); projectId = string(c, "project_id");
            kind = string(c, "kind"); name = string(c, "name"); text = string(c, "text");
            createdAt = number(c, "created_at"); analysis = string(c, "analysis");
            status = string(c, "status"); error = string(c, "error");
            contextRevision = number(c, "analyzed_revision"); this.duplicate = duplicate;
        }
    }

    private static final class Helper extends SQLiteOpenHelper {
        Helper(Context c) { super(c.getApplicationContext(), "casamila_projects.db", null, 1); }
        @Override public void onConfigure(SQLiteDatabase db) { db.setForeignKeyConstraintsEnabled(true); }
        @Override public void onCreate(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE projects (id TEXT PRIMARY KEY, name TEXT NOT NULL, "
                    + "created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, revision INTEGER NOT NULL)");
            db.execSQL("CREATE TABLE entries (id TEXT PRIMARY KEY, project_id TEXT NOT NULL "
                    + "REFERENCES projects(id) ON DELETE CASCADE, kind TEXT NOT NULL, name TEXT NOT NULL, "
                    + "text TEXT NOT NULL, digest TEXT, created_at INTEGER NOT NULL, "
                    + "analysis TEXT NOT NULL DEFAULT '', status TEXT NOT NULL DEFAULT 'pending', "
                    + "error TEXT NOT NULL DEFAULT '', analyzed_revision INTEGER NOT NULL DEFAULT 0, "
                    + "attempt_token TEXT NOT NULL DEFAULT '', UNIQUE(project_id,kind,digest))");
            db.execSQL("CREATE INDEX entry_project_time ON entries(project_id,created_at DESC)");
        }
        @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
            // 不以删库作为升级策略，后续版本在此增加迁移。
            throw new IllegalStateException("项目数据库需要升级，请保留数据并更新应用");
        }
    }

    private static SQLiteDatabase db(Context c) {
        if (helper == null) helper = new Helper(c);
        return helper.getWritableDatabase();
    }

    private static String string(Cursor c, String key) { return c.getString(c.getColumnIndexOrThrow(key)); }
    private static long number(Cursor c, String key) { return c.getLong(c.getColumnIndexOrThrow(key)); }
    private static String id() { return UUID.randomUUID().toString(); }

    private static String name(String raw) {
        String out = raw == null ? "" : raw.trim();
        if (out.isEmpty()) throw new IllegalArgumentException("请填写项目或资料名称");
        if (out.length() > 80) throw new IllegalArgumentException("名称最多 80 字");
        return out;
    }

    private static String text(String raw) {
        String out = raw == null ? "" : raw.replace("\r\n", "\n").trim();
        if (out.isEmpty()) throw new IllegalArgumentException("没有可保存的文字");
        if (out.length() > MAX_TEXT_CHARS)
            throw new IllegalArgumentException("单条最多 " + MAX_TEXT_CHARS + " 字，请拆分后导入；原文未截断保存");
        return out;
    }

    public static List<Project> list(Context c) {
        synchronized (LOCK) {
            List<Project> out = new ArrayList<>();
            try (Cursor q = db(c).query("projects", null, null, null, null, null, "updated_at DESC, rowid DESC")) {
                while (q.moveToNext()) out.add(new Project(q));
            }
            return out;
        }
    }

    private static Project project(SQLiteDatabase db, String projectId) {
        if (projectId == null) return null;
        try (Cursor q = db.query("projects", null, "id=?", new String[]{projectId}, null, null, null)) {
            return q.moveToFirst() ? new Project(q) : null;
        }
    }

    public static Project get(Context c, String projectId) {
        synchronized (LOCK) { return project(db(c), projectId); }
    }

    private static Project requireProject(SQLiteDatabase db, String projectId) {
        Project p = project(db, projectId);
        if (p == null) throw new IllegalArgumentException("项目已删除，请重新选择工程文件");
        return p;
    }

    public static Project create(Context c, String rawName) {
        String cleanName = name(rawName);
        synchronized (LOCK) {
            SQLiteDatabase db = db(c); String projectId = id(); long now = System.currentTimeMillis();
            ContentValues v = new ContentValues(); v.put("id", projectId); v.put("name", cleanName);
            v.put("created_at", now); v.put("updated_at", now); v.put("revision", 1L);
            db.insertOrThrow("projects", null, v);
            return requireProject(db, projectId);
        }
    }

    public static void rename(Context c, String projectId, String rawName) {
        String cleanName = name(rawName);
        synchronized (LOCK) {
            SQLiteDatabase db = db(c); requireProject(db, projectId);
            ContentValues v = new ContentValues(); v.put("name", cleanName); v.put("updated_at", System.currentTimeMillis());
            db.update("projects", v, "id=?", new String[]{projectId});
        }
    }

    public static void remove(Context c, String projectId) {
        synchronized (LOCK) { db(c).delete("projects", "id=?", new String[]{projectId}); }
    }

    /** 倒序返回，新聊天在前；原文、分析与错误均可在后台查看。 */
    public static List<Entry> listEntries(Context c, String projectId) {
        synchronized (LOCK) { return entries(db(c), projectId); }
    }

    private static List<Entry> entries(SQLiteDatabase db, String projectId) {
        List<Entry> out = new ArrayList<>();
        try (Cursor q = db.query("entries", null, "project_id=?", new String[]{projectId}, null, null,
                "created_at DESC, rowid DESC")) {
            while (q.moveToNext()) out.add(new Entry(q, false));
        }
        return out;
    }

    private static Entry entry(SQLiteDatabase db, String projectId, String entryId) {
        try (Cursor q = db.query("entries", null, "project_id=? AND id=?", new String[]{projectId, entryId}, null, null, null)) {
            return q.moveToFirst() ? new Entry(q, false) : null;
        }
    }

    public static Entry getEntry(Context c, String projectId, String entryId) {
        synchronized (LOCK) { return entry(db(c), projectId, entryId); }
    }

    private static String digest(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(64);
            for (byte b : hash) { out.append(Character.forDigit((b >>> 4) & 15, 16)); out.append(Character.forDigit(b & 15, 16)); }
            return out.toString();
        } catch (Exception e) { throw new IllegalStateException("无法校验重复消息", e); }
    }

    /** 内容变化使旧报告失效；保留原报告供回看，不让旧结论冒充当前结论。 */
    private static void changed(SQLiteDatabase db, String projectId) {
        db.execSQL("UPDATE projects SET revision=revision+1,updated_at=? WHERE id=?",
                new Object[]{System.currentTimeMillis(), projectId});
        db.execSQL("UPDATE entries SET status='stale',error='项目资料或聊天已更新，请重新分析' "
                + "WHERE project_id=? AND analysis<>'' AND status<>'analyzing'", new Object[]{projectId});
    }

    public static Entry addManual(Context c, String projectId, String rawName, String rawText) {
        return add(c, projectId, MANUAL, name(rawName), text(rawText));
    }

    public static Entry addChat(Context c, String projectId, String rawText) {
        return add(c, projectId, CHAT, "微信聊天消息", text(rawText));
    }

    private static Entry add(Context c, String projectId, String kind, String entryName, String value) {
        synchronized (LOCK) {
            SQLiteDatabase db = db(c); db.beginTransaction();
            try {
                requireProject(db, projectId);
                String hash = CHAT.equals(kind) ? digest(value) : null;
                if (hash != null) {
                    try (Cursor q = db.query("entries", null, "project_id=? AND kind=? AND digest=?",
                            new String[]{projectId, CHAT, hash}, null, null, null)) {
                        if (q.moveToFirst()) {
                            Entry old = new Entry(q, true);
                            if (!old.text.equals(value)) throw new IllegalStateException("消息校验冲突，请分段导入");
                            db.setTransactionSuccessful(); return old;
                        }
                    }
                }
                String entryId = id(); ContentValues v = new ContentValues();
                v.put("id", entryId); v.put("project_id", projectId); v.put("kind", kind);
                v.put("name", entryName); v.put("text", value); v.put("digest", hash);
                v.put("created_at", System.currentTimeMillis());
                db.insertOrThrow("entries", null, v); changed(db, projectId);
                Entry out = entry(db, projectId, entryId); db.setTransactionSuccessful(); return out;
            } finally { db.endTransaction(); }
        }
    }

    public static void deleteEntry(Context c, String projectId, String entryId) {
        synchronized (LOCK) {
            SQLiteDatabase db = db(c); db.beginTransaction();
            try {
                if (db.delete("entries", "project_id=? AND id=?", new String[]{projectId, entryId}) > 0)
                    changed(db, projectId);
                db.setTransactionSuccessful();
            } finally { db.endTransaction(); }
        }
    }

    public static void saveAnalysis(Context c, String projectId, String entryId, String analysis, String error) {
        synchronized (LOCK) {
            SQLiteDatabase db = db(c); Project p = project(db, projectId);
            if (p == null) return;
            save(db, projectId, entryId, analysis, error, p.revision, null);
        }
    }

    static final class Snapshot {
        final Project project;
        final Entry current;
        final List<Entry> entries;
        final String token;
        Snapshot(Project p, Entry e, List<Entry> all, String token) {
            project = p; current = e; entries = all; this.token = token;
        }
    }

    /** 捕获同一次事务内的内容版本，网络期间不持有数据库锁。 */
    static Snapshot beginAnalysis(Context c, String projectId, String entryId) {
        synchronized (LOCK) {
            SQLiteDatabase db = db(c); db.beginTransaction();
            try {
                Project p = requireProject(db, projectId); Entry e = entry(db, projectId, entryId);
                if (e == null || !CHAT.equals(e.kind)) throw new IllegalArgumentException("聊天记录已删除，请重新导入");
                String token = id(); ContentValues v = new ContentValues();
                v.put("status", "analyzing"); v.put("error", ""); v.put("attempt_token", token);
                db.update("entries", v, "project_id=? AND id=?", new String[]{projectId, entryId});
                Snapshot out = new Snapshot(p, e, entries(db, projectId), token);
                db.setTransactionSuccessful(); return out;
            } finally { db.endTransaction(); }
        }
    }

    /** 删除/重试后迟到的请求不得复活记录或覆盖更新的一次分析。 */
    static boolean finishAnalysis(Context c, Snapshot snapshot, String analysis, String error) {
        synchronized (LOCK) {
            return save(db(c), snapshot.project.id, snapshot.current.id, analysis, error,
                    snapshot.project.revision, snapshot.token);
        }
    }

    private static boolean save(SQLiteDatabase db, String projectId, String entryId, String analysis,
                                String error, long revision, String token) {
        Project p = project(db, projectId); if (p == null) return false;
        Entry e = entry(db, projectId, entryId); if (e == null) return false;
        boolean ok = analysis != null && !analysis.trim().isEmpty() && (error == null || error.isEmpty());
        ContentValues v = new ContentValues();
        if (ok) { v.put("analysis", analysis.trim()); v.put("analyzed_revision", revision); }
        String message = error == null ? "" : error;
        if (ok && revision != p.revision) {
            v.put("status", "stale"); message = "分析期间项目资料或聊天已变化，请重新分析";
        } else v.put("status", ok ? "done" : "error");
        v.put("error", message); v.put("attempt_token", "");
        String where = "project_id=? AND id=?" + (token == null ? "" : " AND attempt_token=?");
        String[] args = token == null ? new String[]{projectId, entryId} : new String[]{projectId, entryId, token};
        return db.update("entries", v, where, args) > 0;
    }
}
