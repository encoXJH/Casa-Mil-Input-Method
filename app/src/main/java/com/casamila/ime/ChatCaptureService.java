package com.casamila.ime;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.Context;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** User-started capture ball. Only the Screenshot button saves a frame; finish starts local OCR and text-only AI. */
public final class ChatCaptureService extends Service {
    public static final String ACTION_START="com.casamila.ime.CAPTURE_START", ACTION_CANCEL="com.casamila.ime.CAPTURE_CANCEL",
            ACTION_SHOW_BALL="com.casamila.ime.CAPTURE_SHOW_BALL";
    private static final String CHANNEL="chat_capture";
    private static final int NOTICE=2403;
    private static volatile String runningBatch="";
    private static volatile String overlayReadyBatch="";
    public static boolean isRunning(String batchId) { return batchId!=null&&!batchId.isEmpty()&&batchId.equals(runningBatch); }
    /** A queued/running service is not proof that WindowManager attached the ball. */
    public static boolean isOverlayReady(String batchId) { return batchId!=null&&!batchId.isEmpty()&&batchId.equals(overlayReadyBatch); }
    public static void cancelProject(Context context,String projectId) {
        String running=runningBatch;ChatCaptureStore.Batch batch=ChatCaptureStore.get(context,running);
        if(batch==null||projectId==null||!projectId.equals(batch.projectId))return;
        context.startService(new Intent(context,ChatCaptureService.class).setAction(ACTION_CANCEL).putExtra("batch_id",batch.id));
    }

    private final Handler main=new Handler(Looper.getMainLooper());
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final ChatCaptureSession session=new ChatCaptureSession(ChatCaptureStore.MAX_IMAGES);
    private HandlerThread frames;
    private Handler frameHandler;
    private WindowManager windows;
    private LinearLayout overlay,menu;
    private TextView ball,shotButton,finishButton;
    private WindowManager.LayoutParams overlayParams;
    private MediaProjection projection;
    private VirtualDisplay display;
    private ImageReader reader;
    private String batchId="",projectId="";
    private volatile long requestedFrameToken;
    private final ChatCaptureFrames<Image> captureFrames=new ChatCaptureFrames<>(image->{try{image.close();}catch(RuntimeException ignored){}});
    private boolean stoppingProjection;
    private volatile boolean destroyed;
    private boolean notificationChannelCreated;
    private int width,height,density;

    @Override public void onCreate() {
        super.onCreate(); MiraTheme.applyTheme(this);
        frames=new HandlerThread("chat-capture-frames"); frames.start(); frameHandler=new Handler(frames.getLooper());
        windows=(WindowManager)getSystemService(WINDOW_SERVICE);
    }

    @Override public int onStartCommand(Intent intent,int flags,int startId) {
        if(intent==null) { stopSelf(); return START_NOT_STICKY; }
        if(ACTION_CANCEL.equals(intent.getAction())) {
            String target=intent.getStringExtra("batch_id");
            if(batchId.isEmpty())stopSelf();
            else if(target==null||target.equals(batchId))cancel("本次截图或分析已取消");
            return START_NOT_STICKY;
        }
        if(ACTION_SHOW_BALL.equals(intent.getAction())) {
            String target=intent.getStringExtra("batch_id");
            if(batchId.isEmpty())stopSelf();
            else if(target!=null&&target.equals(batchId)&&current()&&session.capturing()) {
                // A screenshot temporarily hides the ball; its normal completion will restore it.
                if(!session.saving()) {
                    try { showOrRestoreBall(); }
                    catch(RuntimeException e) { fail(friendly(e,"截图浮球未能显示，请重新允许悬浮显示后重试")); }
                }
            }
            return START_NOT_STICKY;
        }
        if(!ACTION_START.equals(intent.getAction())||!batchId.isEmpty()) return START_NOT_STICKY;
        String suppliedBatch=intent.getStringExtra("batch_id"), suppliedProject=intent.getStringExtra("project_id");
        if(suppliedBatch==null||suppliedProject==null) { stopSelf(); return START_NOT_STICKY; }
        batchId=suppliedBatch;projectId=suppliedProject;
        ChatCaptureStore.Batch stored=ChatCaptureStore.get(this,batchId);
        if(stored==null||!"capturing".equals(stored.status)||!projectId.equals(stored.projectId)||!ChatCaptureStore.isCurrent(this,batchId)) {
            fail("截图批次或所属工程已失效，请重新开始本轮截图"); return START_NOT_STICKY;
        }
        runningBatch=batchId;
        try {
            foreground("正在启动截图浮球，请稍候",true);
            if(!Settings.canDrawOverlays(this)) throw new IllegalStateException("悬浮显示权限已关闭，请重新允许后开始截图");
            if(ProjectStore.get(this,projectId)==null) throw new IllegalStateException("工程项目已删除，请重新选择");
            Intent permission=intent.getParcelableExtra("result_data");
            int result=intent.getIntExtra("result_code",Activity.RESULT_CANCELED);
            if(permission==null||result!=Activity.RESULT_OK) throw new IllegalStateException("截图授权已失效，请重新开始");
            MediaProjectionManager manager=(MediaProjectionManager)getSystemService(MEDIA_PROJECTION_SERVICE);
            projection=manager.getMediaProjection(result,permission);
            if(projection==null) throw new IllegalStateException("未获得本次屏幕共享授权");
            projection.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() { if(!stoppingProjection&&!destroyed) cancel("屏幕共享已被系统或用户停止，未继续截图"); }
                @Override public void onCapturedContentResize(int w,int h) { if(Build.VERSION.SDK_INT>=34&&w>0&&h>0) resize(w,h); }
            },main);
            DisplayMetrics metrics=new DisplayMetrics(); windows.getDefaultDisplay().getRealMetrics(metrics);
            width=metrics.widthPixels; height=metrics.heightPixels; density=metrics.densityDpi;
            reader=newReader(width,height);
            // Exactly one VirtualDisplay per consent. Resize only updates this display's Surface.
            display=projection.createVirtualDisplay("CasaMila chat capture",width,height,density,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,reader.getSurface(),null,main);
            showBall();
        } catch(Exception e) { fail(friendly(e,"无法启动截图浮球，请重新授权后重试")); }
        return START_NOT_STICKY;
    }

    private ImageReader newReader(int w,int h) {
        // One retained image still leaves two slots for acquireLatestImage to discard obsolete frames.
        ImageReader next=ImageReader.newInstance(w,h,PixelFormat.RGBA_8888,3);
        next.setOnImageAvailableListener(this::onFrame,frameHandler); return next;
    }
    private void resize(int w,int h) {
        if(projection==null||display==null||!session.capturing()||(w==width&&h==height)) return;
        try {
            ImageReader previous=reader; ImageReader next=newReader(w,h);
            display.resize(w,h,density); display.setSurface(next.getSurface()); reader=next; width=w; height=h;
            if(previous!=null) previous.close();
        } catch(RuntimeException e) { fail(friendly(e,"屏幕尺寸变化后截图未能继续，请重新开始这一批截图")); }
    }
    @Override public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        if(windows!=null&&Build.VERSION.SDK_INT<34) {
            DisplayMetrics metrics=new DisplayMetrics(); windows.getDefaultDisplay().getRealMetrics(metrics); resize(metrics.widthPixels,metrics.heightPixels);
        }
    }

    private void showBall() {
        clearOverlayReadiness();
        overlay=new LinearLayout(this); overlay.setGravity(Gravity.CENTER_VERTICAL); overlay.setPadding(dp(3),dp(3),dp(3),dp(3));
        overlay.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View view) { confirmOverlayAttached(); }
            @Override public void onViewDetachedFromWindow(View view) { if(overlay==view)clearOverlayReadiness(); }
        });
        ball=new TextView(this); ball.setText("截"); ball.setTextColor(MiraTheme.ACCENT_TEXT); ball.setTextSize(13); ball.setTypeface(null,Typeface.BOLD); ball.setGravity(Gravity.CENTER);
        ball.setBackground(bg(MiraTheme.ACCENT,22)); overlay.addView(ball,new LinearLayout.LayoutParams(dp(34),dp(34)));
        menu=new LinearLayout(this); menu.setGravity(Gravity.CENTER_VERTICAL); menu.setPadding(dp(5),0,0,0); menu.setVisibility(View.GONE);
        shotButton=button("截图",this::takeShot); finishButton=button("截图完成",this::finishCaptures); menu.addView(shotButton); menu.addView(finishButton); overlay.addView(menu);
        overlayParams=new WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT,WindowManager.LayoutParams.WRAP_CONTENT,
                Build.VERSION.SDK_INT>=26?WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY:WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE|WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,PixelFormat.TRANSLUCENT);
        overlayParams.gravity=Gravity.TOP|Gravity.START; overlayParams.x=dp(10); overlayParams.y=dp(170);
        final float[] touch=new float[4]; final boolean[] moved={false};
        ball.setOnTouchListener((v,event)->{
            if(event.getAction()==MotionEvent.ACTION_DOWN) { touch[0]=event.getRawX();touch[1]=event.getRawY();touch[2]=overlayParams.x;touch[3]=overlayParams.y;moved[0]=false;return true; }
            if(event.getAction()==MotionEvent.ACTION_MOVE) {
                float dx=event.getRawX()-touch[0],dy=event.getRawY()-touch[1]; if(Math.abs(dx)+Math.abs(dy)>dp(7)) moved[0]=true;
                if(moved[0]) { overlayParams.x=Math.max(0,(int)(touch[2]+dx));overlayParams.y=Math.max(0,(int)(touch[3]+dy));try{windows.updateViewLayout(overlay,overlayParams);}catch(RuntimeException ignored){} } return true;
            }
            if(event.getAction()==MotionEvent.ACTION_UP) { if(!moved[0])menu.setVisibility(menu.getVisibility()==View.VISIBLE?View.GONE:View.VISIBLE);return true; }
            return true;
        });
        windows.addView(overlay,overlayParams);
        confirmOverlayAttached();
    }

    private void confirmOverlayAttached() {
        final LinearLayout candidate=overlay;
        if(candidate==null)return;
        candidate.post(()->{
            if(!destroyed&&overlay==candidate&&current()&&session.capturing()
                    &&candidate.isAttachedToWindow()&&candidate.getWindowToken()!=null
                    &&candidate.getVisibility()==View.VISIBLE) overlayReadyBatch=batchId;
        });
    }

    private void clearOverlayReadiness() {
        if(batchId!=null&&batchId.equals(overlayReadyBatch))overlayReadyBatch="";
    }

    /** Re-entry repairs a hidden/off-screen ball; it never consumes a projection token again. */
    private void showOrRestoreBall() {
        if(!Settings.canDrawOverlays(this))throw new IllegalStateException("悬浮显示权限已关闭");
        clearOverlayReadiness();
        if(overlay==null||!overlay.isAttachedToWindow()) {
            removeOverlay();
            showBall();
            return;
        }
        menu.setVisibility(View.GONE);
        overlay.setVisibility(View.VISIBLE);
        overlayParams.x=dp(10);overlayParams.y=dp(170);
        windows.updateViewLayout(overlay,overlayParams);
        confirmOverlayAttached();
    }
    private TextView button(String text,Runnable action) {
        TextView b=new TextView(this);b.setText(text);b.setTextSize(13);b.setTextColor(MiraTheme.KEY_TEXT);b.setGravity(Gravity.CENTER);b.setPadding(dp(12),dp(10),dp(12),dp(10));b.setBackground(bg(MiraTheme.KEY,10));
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-2,dp(38));p.setMargins(dp(3),0,dp(3),0);b.setLayoutParams(p);b.setOnClickListener(v->action.run());return b;
    }
    private GradientDrawable bg(int color,int radius) { GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(dp(radius));d.setStroke(dp(1),MiraTheme.STROKE);return d; }

    private void takeShot() {
        if(!current()||!session.capturing()) return;
        long token=session.requestShot();
        if(token==0) { toast(session.saving()?"上一张正在保存，请稍候":"每批最多30张，请点截图完成"); return; }
        frameHandler.post(()->captureFrames.begin(token));
        requestedFrameToken=token;
        clearOverlayReadiness();
        overlay.setVisibility(View.GONE);
        CasamilaIME.hideForCapture();
        // A static chat may produce its final clean frame before this delay. Retain that frame instead
        // of waiting for another content change after the ball and keyboard have disappeared.
        main.postDelayed(()->{
            if(!current()||!session.accepts(token))return;
            frameHandler.post(()->{
                if(destroyed||requestedFrameToken!=token)return;
                Image selected=captureFrames.settle(token);
                if(selected!=null) { requestedFrameToken=0;saveFrame(selected,token); }
            });
        },380);
        main.postDelayed(()->{
            if(current()&&session.failed(token)) { requestedFrameToken=0;frameHandler.post(captureFrames::clear);restoreBall();toast("没有收到可用截图，请确认屏幕共享仍在进行后重试"); }
        },5000);
    }
    private void onFrame(ImageReader source) {
        Image image=null;
        try {
            image=source.acquireLatestImage();if(image==null)return;
            long token=requestedFrameToken;
            if(token==0||destroyed)return;
            Image incoming=image;image=null;Image selected=captureFrames.offer(token,incoming);
            if(selected!=null) { requestedFrameToken=0;saveFrame(selected,token); }
        } catch(RuntimeException ignored) { /* A display resize/stop can invalidate an old ImageReader callback. */ }
        finally { if(image!=null)image.close(); }
    }
    private void saveFrame(Image image,long token) {
        Bitmap padded=null,bitmap=null;
        File imageFile=null;
        try {
            if(destroyed||!current())return;
            Image.Plane plane=image.getPlanes()[0]; int stride=plane.getPixelStride(),row=plane.getRowStride();
            if(stride!=4||image.getWidth()<1||image.getHeight()<1)throw new IllegalStateException("本次截图格式无法读取");
            int paddedWidth=row/stride;
            if(paddedWidth<image.getWidth())throw new IllegalStateException("截图行数据不完整");
            padded=Bitmap.createBitmap(paddedWidth,image.getHeight(),Bitmap.Config.ARGB_8888);
            ByteBuffer buffer=plane.getBuffer(); buffer.rewind();
            int required=padded.getByteCount();
            if(buffer.remaining()<required) {
                // Some devices omit the padding at the end of the last row.
                ByteBuffer filled=ByteBuffer.allocate(required);filled.put(buffer);filled.rewind();padded.copyPixelsFromBuffer(filled);
            } else padded.copyPixelsFromBuffer(buffer);
            // Full-display frames are opaque. Some RGBX producers leave the unused alpha byte
            // at zero; retain the actual RGB while preventing an invisible PNG. Black frames stay black.
            padded.setHasAlpha(false);
            bitmap=Bitmap.createBitmap(padded,0,0,image.getWidth(),image.getHeight());
            bitmap.setHasAlpha(false);
            File dir=ChatCaptureStore.directory(this,batchId);
            imageFile=new File(dir,"shot-"+System.currentTimeMillis()+"-"+token+".png");
            try(FileOutputStream out=new FileOutputStream(imageFile)) { if(!bitmap.compress(Bitmap.CompressFormat.PNG,100,out))throw new IllegalStateException("截图保存失败"); }
            final File saved=imageFile; final long capturedToken=token;
            main.post(()->{
                if(!current()||!session.accepts(capturedToken)) { saved.delete(); return; }
                try {
                    ChatCaptureStore.Batch batch=ChatCaptureStore.append(this,batchId,saved);
                    if(batch==null) { saved.delete(); return; }
                    if(!session.saved(capturedToken))return;
                    restoreBall();ball.setText(String.valueOf(batch.count));
                    try { foreground("已截图 "+batch.count+" 张，继续滚动聊天后可再次截图",true); }catch(RuntimeException ignored){}
                    toast("已截图 "+batch.count+" 张");
                } catch(RuntimeException e) { saved.delete();session.failed(capturedToken);restoreBall();toast("截图未保存，请重试"); }
            });
        } catch(Exception|OutOfMemoryError e) {
            if(imageFile!=null)imageFile.delete();final long failedToken=token;
            main.post(()->{ if(current()&&session.failed(failedToken)){restoreBall();toast("截图未成功，请重试；如为受保护页面，系统可能不允许截图");} });
        } finally {
            if(bitmap!=null&&!bitmap.isRecycled())bitmap.recycle();
            if(padded!=null&&!padded.isRecycled())padded.recycle();
            if(image!=null)image.close();
        }
    }
    private void restoreBall() { if(overlay!=null&&!destroyed){menu.setVisibility(View.GONE);overlay.setVisibility(View.VISIBLE);confirmOverlayAttached();} }

    private void finishCaptures() {
        if(!current())return;
        if(!session.finish()) { toast(session.saving()?"当前截图仍在保存，请稍候再点完成":"请至少截一张聊天画面");return; }
        ChatCaptureStore.Batch batch=ChatCaptureStore.get(this,batchId);
        removeOverlay();releaseProjection();
        ChatCaptureStore.update(this,batchId,"recognizing","","",null,null,0,batch.count);
        try { foreground("正在本地识别 "+batch.count+" 张截图，结束后下滑空格查看",false); }
        catch(RuntimeException e) { fail(friendly(e,"本地识别服务未能继续，请重新开始截图"));return; }
        worker.execute(()->recognizeAndAnalyze(batch));
    }
    private void recognizeAndAnalyze(ChatCaptureStore.Batch batch) {
        try {
            List<Uri> uris=new ArrayList<>();for(String path:batch.images)uris.add(Uri.fromFile(new File(path)));
            List<ChatScreenshotOcr.Page> pages=ChatScreenshotOcr.recognize(this,uris,(processed,total,note)->{
                if(!current())return;
                ChatCaptureStore.update(this,batchId,"recognizing",null,null,null,null,processed,total);
                main.post(()->{if(current())foreground("正在本地识别第 "+processed+"/"+total+" 张截图",false);});
            },true);
            if(!current())return;
            StringBuilder text=new StringBuilder("【识别说明】以下文字由用户主动截图后在本机OCR识别，尚未经人工核对。"
                    + "截图之外或裁剪边缘未纳入的内容不能据此判定为双方未讨论；相似的跨截图消息保留，可能含重复。\n\n"),errors=new StringBuilder();
            if(pages.size()!=uris.size())errors.append("部分截图没有返回识别结果。\n");
            for(ChatScreenshotOcr.Page page:pages) {
                if(!page.error.isEmpty()||page.text.trim().isEmpty()) errors.append("截图 ").append(page.index+1).append("：").append(page.error.isEmpty()?"未识别到文字":page.error).append('\n');
                if(text.length()>0)text.append("\n\n");
                text.append("【截图 ").append(page.index+1).append("】\n");
                if(!page.note.isEmpty())text.append("【识别范围】").append(page.note).append('\n');
                text.append(page.text);
            }
            if(!errors.toString().isEmpty()) { finishError(text.toString(),"本批未发送给AI，存在未识别完整的截图：\n"+errors);return; }
            if(text.length()>ProjectStore.MAX_TEXT_CHARS) { finishError(text.toString(),"识别结果超过单批20000字，未截断保存或分析；请分成更小批次重新截图");return; }
            if(!current())return;
            ChatCaptureStore.update(this,batchId,"analyzing",text.toString(),"",null,null,batch.count,batch.count);
            main.post(()->{if(current())foreground("聊天文字已识别，正在分析沟通问题",false);});
            if(!current())return;
            ProjectStore.Entry entry=ProjectStore.addChat(this,projectId,text.toString());
            if(!current())return;
            ChatCaptureStore.update(this,batchId,"analyzing",null,null,null,entry.id,batch.count,batch.count);
            String result=ProjectAnalyzer.analyze(this,projectId,entry.id);
            if(!current())return;
            ProjectStore.Entry latest=ProjectStore.getEntry(this,projectId,entry.id);
            if(latest==null) { finishError(text.toString(),"工程项目或聊天记录已删除，未保存分析结果");return; }
            String error=latest.error;
            String status=(result!=null&&!latest.analysis.isEmpty()&&"done".equals(latest.status))?"done":"error";
            if(!"done".equals(status)&&error.isEmpty())error="本次分析尚未完成，识别文字已保留，请在工程中重试";
            ChatCaptureStore.update(this,batchId,status,text.toString(),error,latest.analysis,entry.id,batch.count,batch.count);
            main.post(this::stopQuietly);
        } catch(Exception e) { if(current())finishError(null,friendly(e,"截图识别或分析未完成，已保存的原图仍保留在本批次")); }
    }
    private void finishError(String text,String message) {
        ChatCaptureStore.Batch batch=ChatCaptureStore.get(this,batchId);
        ChatCaptureStore.update(this,batchId,"error",text,message,null,null,batch==null?0:batch.processed,batch==null?0:batch.count);
        main.post(this::stopQuietly);
    }

    private boolean current() { return !destroyed&&!Thread.currentThread().isInterrupted()&&ChatCaptureStore.isCurrent(this,batchId)&&!ChatCaptureStore.terminal(status()); }
    private String status() { ChatCaptureStore.Batch b=ChatCaptureStore.get(this,batchId);return b==null?"cancelled":b.status; }
    private void fail(String message) {
        try { ChatCaptureStore.Batch b=ChatCaptureStore.get(this,batchId);ChatCaptureStore.update(this,batchId,"error",null,message,null,null,b==null?0:b.processed,b==null?0:b.count); }catch(RuntimeException ignored){}
        toast(message);stopQuietly();
    }
    private void cancel(String message) {
        session.stop();requestedFrameToken=0;
        try { ChatCaptureStore.Batch b=ChatCaptureStore.get(this,batchId);ChatCaptureStore.update(this,batchId,"cancelled",null,message,null,null,b==null?0:b.processed,b==null?0:b.count); }catch(RuntimeException ignored){}
        worker.shutdownNow();stopQuietly();
    }
    private void stopQuietly() { removeOverlay();releaseProjection();stopForeground(true);stopSelf(); }
    private void releaseProjection() {
        stoppingProjection=true;requestedFrameToken=0;
        if(frameHandler!=null)frameHandler.post(captureFrames::clear);
        if(display!=null){display.release();display=null;}
        if(reader!=null){reader.close();reader=null;}
        if(projection!=null){projection.stop();projection=null;}
    }
    private void removeOverlay() { clearOverlayReadiness();if(overlay!=null){try{windows.removeView(overlay);}catch(RuntimeException ignored){}overlay=null;menu=null;} }

    private void foreground(String message,boolean capturing) {
        if(Build.VERSION.SDK_INT>=26&&!notificationChannelCreated) {
            NotificationManager manager=(NotificationManager)getSystemService(NOTIFICATION_SERVICE);
            if(manager==null)throw new IllegalStateException("系统通知服务不可用");
            manager.createNotificationChannel(new NotificationChannel(CHANNEL,"聊天截图与分析",NotificationManager.IMPORTANCE_LOW));
            notificationChannelCreated=true;
        }
        Intent show=new Intent(this,MainActivity.class).putExtra("capture_results",true).putExtra("project_id",projectId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent open=PendingIntent.getActivity(this,NOTICE,show,PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE);
        PendingIntent cancel=PendingIntent.getService(this,NOTICE,new Intent(this,ChatCaptureService.class).setAction(ACTION_CANCEL).putExtra("batch_id",batchId),PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder=Build.VERSION.SDK_INT>=26?new Notification.Builder(this,CHANNEL):new Notification.Builder(this);
        Notification notification=builder.setSmallIcon(android.R.drawable.ic_menu_camera).setContentTitle("米拉之家 · 聊天截图")
                .setContentText(message).setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
                .addAction(new Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel,"取消",cancel).build()).build();
        if(Build.VERSION.SDK_INT>=29)startForeground(NOTICE,notification,capturing?ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION:ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        else startForeground(NOTICE,notification);
    }
    private String friendly(Exception e,String fallback) {
        String type=e==null?"UnknownException":e.getClass().getSimpleName();
        String message=e==null||e.getMessage()==null?"":e.getMessage().replace('\n',' ').replace('\r',' ').trim();
        String detail=fallback+"\n诊断："+type+(message.isEmpty()?"":" · "+message);
        return detail.length()>300?detail.substring(0,300):detail;
    }
    private int dp(int value) { return Math.round(value*getResources().getDisplayMetrics().density); }
    private void toast(String value) { main.post(()->Toast.makeText(this,value,Toast.LENGTH_LONG).show()); }
    @Override public IBinder onBind(Intent intent) { return null; }
    @Override public void onTaskRemoved(Intent intent) { cancel("应用任务已关闭，本次截图或分析已停止");super.onTaskRemoved(intent); }
    @Override public void onDestroy() {
        destroyed=true;session.stop();requestedFrameToken=0;removeOverlay();releaseProjection();worker.shutdownNow();
        if(batchId!=null&&batchId.equals(runningBatch))runningBatch="";
        try { ChatCaptureStore.Batch batch=ChatCaptureStore.get(this,batchId);if(batch!=null&&!ChatCaptureStore.terminal(batch.status))ChatCaptureStore.update(this,batchId,"cancelled",null,"截图服务已停止，已有截图仍保留",null,null,batch.processed,batch.count); }catch(RuntimeException ignored){}
        if(frames!=null)frames.quitSafely();main.removeCallbacksAndMessages(null);super.onDestroy();
    }
}
