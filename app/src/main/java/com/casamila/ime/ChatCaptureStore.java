package com.casamila.ime;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/** Persistent capture-batch state. Images stay in this app's private directory, never in the gallery. */
public final class ChatCaptureStore {
    public static final int MAX_IMAGES = 30;
    private static final String PREFS = "casamila_chat_capture", KEY = "batches", ACTIVE = "active";
    private static final Object LOCK = new Object();
    private ChatCaptureStore() {}

    public static final class Batch {
        public final String id, projectId, status, text, error, analysis, entryId;
        public final int count, processed, total;
        public final long createdAt;
        public final List<String> images;
        Batch(JSONObject o) {
            id=o.optString("id"); projectId=o.optString("projectId"); status=o.optString("status");
            text=o.optString("text"); error=o.optString("error"); analysis=o.optString("analysis"); entryId=o.optString("entryId");
            processed=o.optInt("processed"); total=o.optInt("total"); createdAt=o.optLong("createdAt");
            List<String> paths=new ArrayList<>(); JSONArray a=o.optJSONArray("images");
            if(a!=null) for(int i=0;i<a.length();i++) paths.add(a.optString(i));
            images=Collections.unmodifiableList(paths); count=paths.size();
        }
    }

    private static SharedPreferences prefs(Context c) { return c.getApplicationContext().getSharedPreferences(PREFS,Context.MODE_PRIVATE); }
    private static JSONArray load(Context c) {
        try { return new JSONArray(prefs(c).getString(KEY,"[]")); }
        catch(Exception e) { return new JSONArray(); }
    }
    private static int index(JSONArray a,String id) {
        for(int i=0;i<a.length();i++) { JSONObject o=a.optJSONObject(i); if(o!=null&&id.equals(o.optString("id"))) return i; }
        return -1;
    }
    public static Batch latest(Context c) { return latest(c,null); }
    public static Batch latest(Context c,String projectId) {
        synchronized(LOCK) {
            JSONArray a=load(c);
            for(int i=a.length()-1;i>=0;i--) {
                JSONObject o=a.optJSONObject(i);
                if(o!=null&&(projectId==null||projectId.isEmpty()||projectId.equals(o.optString("projectId")))) return new Batch(o);
            }
            return null;
        }
    }
    public static Batch get(Context c,String id) {
        if(id==null) return null;
        synchronized(LOCK) { JSONArray a=load(c); int i=index(a,id); return i<0?null:new Batch(a.optJSONObject(i)); }
    }
    public static boolean isCurrent(Context c,String id) {
        synchronized(LOCK) { return id!=null&&id.equals(prefs(c).getString(ACTIVE,"")); }
    }
    public static boolean terminal(String status) { return "done".equals(status)||"error".equals(status)||"cancelled".equals(status); }

    /** User-confirmed project deletion removes only that project's batches and their known private UUID directories. */
    public static void removeProject(Context c,String projectId) {
        if(projectId==null||projectId.isEmpty())return;
        synchronized(LOCK) {
            JSONArray old=load(c),next=new JSONArray();List<String> removed=new ArrayList<>();
            String active=prefs(c).getString(ACTIVE,"");boolean clearActive=false;
            for(int i=0;i<old.length();i++) {
                JSONObject o=old.optJSONObject(i);if(o==null)continue;
                if(projectId.equals(o.optString("projectId"))) { String id=o.optString("id");removed.add(id);if(id.equals(active))clearActive=true; }
                else next.put(o);
            }
            SharedPreferences.Editor edit=prefs(c).edit().putString(KEY,next.toString());
            if(clearActive)edit.remove(ACTIVE);
            if(!edit.commit())throw new IllegalStateException("无法删除项目截图记录，请重试");
            for(String id:removed)deletePrivateDirectory(c,id);
        }
    }

    public static Batch create(Context c,String projectId) {
        if(projectId==null||projectId.isEmpty()) throw new IllegalArgumentException("请先选择工程项目");
        synchronized(LOCK) {
            try {
                JSONArray old=load(c), next=new JSONArray();
                for(int i=0;i<old.length();i++) {
                    JSONObject o=old.optJSONObject(i); if(o==null) continue;
                    if(!terminal(o.optString("status"))) o.put("status","cancelled").put("error","已开始新的截图批次，上一批次已停止");
                    if(i>=old.length()-4) next.put(o);
                }
                String id=UUID.randomUUID().toString();
                JSONObject o=new JSONObject().put("id",id).put("projectId",projectId).put("status","capturing")
                        .put("text","").put("error","").put("analysis","").put("entryId","")
                        .put("processed",0).put("total",0).put("createdAt",System.currentTimeMillis()).put("images",new JSONArray());
                File dir=directory(c,id); if(!dir.isDirectory()&&!dir.mkdirs()) throw new IOException("无法建立截图存储目录");
                next.put(o);
                if(!prefs(c).edit().putString(KEY,next.toString()).putString(ACTIVE,id).commit()) throw new IOException("无法保存截图批次");
                // At most five batches. Delete only old UUID directories beneath this feature's private root.
                for(int i=0;i<old.length()-4;i++) {
                    JSONObject prior=old.optJSONObject(i); if(prior!=null) deletePrivateDirectory(c,prior.optString("id"));
                }
                return new Batch(o);
            } catch(Exception e) { throw new IllegalStateException("截图批次创建失败，请重试",e); }
        }
    }

    public static File directory(Context c,String id) throws IOException {
        if(id==null||!id.matches("[a-fA-F0-9-]{36}")) throw new IOException("截图批次标识无效");
        File root=new File(c.getApplicationContext().getFilesDir(),"chat_capture").getCanonicalFile();
        File dir=new File(root,id).getCanonicalFile();
        if(!dir.getPath().startsWith(root.getPath()+File.separator)) throw new IOException("截图路径无效");
        return dir;
    }

    public static Batch append(Context c,String id,File image) {
        synchronized(LOCK) {
            if(!isCurrent(c,id)) return null;
            try {
                JSONArray a=load(c); int i=index(a,id); if(i<0) return null;
                JSONObject o=a.optJSONObject(i); if(!"capturing".equals(o.optString("status"))) return null;
                JSONArray images=o.optJSONArray("images"); if(images==null) images=new JSONArray();
                if(images.length()>=MAX_IMAGES) throw new IllegalStateException("每批最多30张截图，请先点截图完成");
                File dir=directory(c,id); File actual=image.getCanonicalFile();
                if(!actual.getPath().startsWith(dir.getPath()+File.separator)||!actual.isFile()) throw new IOException("截图文件不存在");
                images.put(actual.getPath()); o.put("images",images).put("total",images.length());
                if(!prefs(c).edit().putString(KEY,a.toString()).commit()) throw new IOException("无法保存截图列表");
                return new Batch(o);
            } catch(RuntimeException e) { throw e; }
            catch(Exception e) { throw new IllegalStateException("截图保存失败，请重试",e); }
        }
    }

    /** Only the active nonterminal batch can advance. Late callbacks cannot overwrite a newer/cancelled run. */
    public static Batch update(Context c,String id,String status,String text,String error,String analysis,String entryId,int processed,int total) {
        synchronized(LOCK) {
            if(!isCurrent(c,id)) return null;
            try {
                JSONArray a=load(c); int i=index(a,id); if(i<0) return null;
                JSONObject o=a.optJSONObject(i); if(terminal(o.optString("status"))) return null;
                o.put("status",status);
                if(text!=null) o.put("text",text);
                if(error!=null) o.put("error",error);
                if(analysis!=null) o.put("analysis",analysis);
                if(entryId!=null) o.put("entryId",entryId);
                o.put("processed",Math.max(0,processed)).put("total",Math.max(0,total));
                if(!prefs(c).edit().putString(KEY,a.toString()).commit()) throw new IOException("无法保存截图进度");
                return new Batch(o);
            } catch(Exception e) { throw new IllegalStateException("截图进度保存失败",e); }
        }
    }

    private static void deletePrivateDirectory(Context c,String id) {
        try {
            File dir=directory(c,id); File[] files=dir.listFiles();
            if(files!=null) for(File file:files) {
                File actual=file.getCanonicalFile();
                if(actual.getParentFile().equals(dir)&&actual.isFile()) actual.delete();
            }
            dir.delete();
        } catch(IOException ignored) {}
    }
}
