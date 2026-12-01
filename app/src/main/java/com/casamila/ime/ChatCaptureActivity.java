package com.casamila.ime;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionManager;
import android.media.projection.MediaProjectionConfig;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.Button;

/** Explicit permission bridge. Returns to the chat after starting the capture ball, never opens results. */
public final class ChatCaptureActivity extends Activity {
    public static final String EXTRA_PROJECT_ID="project_id";
    private static final int OVERLAY=2401, CAPTURE=2402;
    private String projectId="",batchId="";
    private boolean handedOff,waiting;
    private int waitingRequest;
    private boolean resumed,failed,booted;
    private TextView status;
    private Button retry;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final CaptureLaunchGate launchGate=new CaptureLaunchGate();
    private final Runnable checkReady=new Runnable() {
        @Override public void run() {
            if(isFinishing()||isDestroyed()||!waiting||waitingRequest!=-1)return;
            ChatCaptureStore.Batch batch=ChatCaptureStore.get(ChatCaptureActivity.this,batchId);
            boolean terminal=batch==null||ChatCaptureStore.terminal(batch.status);
            boolean processing=batch!=null&&("recognizing".equals(batch.status)||"analyzing".equals(batch.status));
            CaptureLaunchGate.Decision decision=launchGate.check(SystemClock.elapsedRealtime(),ChatCaptureService.isOverlayReady(batchId),processing,terminal);
            if(decision==CaptureLaunchGate.Decision.READY) { handedOff=true;moveTaskToBack(true);finish(); }
            else if(decision==CaptureLaunchGate.Decision.FAILED) {
                fail(batch!=null&&!batch.error.isEmpty()?batch.error:"未能确认悬浮球显示，请检查悬浮显示权限后重新启动。");
                ChatCaptureService.cancelProject(ChatCaptureActivity.this,projectId);
            } else main.postDelayed(this,150);
        }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        MiraTheme.applyTheme(this);
        LinearLayout page=new LinearLayout(this); page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(24),dp(32),dp(24),dp(24)); page.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable bg=new GradientDrawable(); bg.setColor(MiraTheme.PAGE_SURFACE); bg.setCornerRadius(dp(18)); page.setBackground(bg);
        TextView title=new TextView(this); title.setText("聊天截图浮球"); title.setTextSize(22); title.setTypeface(null,Typeface.BOLD); title.setTextColor(MiraTheme.PAGE_TITLE); page.addView(title);
        TextView help=new TextView(this); help.setText("允许悬浮显示和本次屏幕共享后，返回微信。\n点小浮球 → 截图，可滚动聊天后继续截图。\n点“截图完成”才会识别文字并分析；下滑空格可查看结果。");
        help.setTextSize(15); help.setTextColor(MiraTheme.PAGE_INK); help.setPadding(0,dp(18),0,0); page.addView(help); setContentView(page);
        status=new TextView(this);status.setTextSize(15);status.setTextColor(MiraTheme.PAGE_INK);status.setPadding(0,dp(18),0,dp(12));page.addView(status);
        retry=new Button(this);retry.setAllCaps(false);retry.setText("继续授权并启动");retry.setTextColor(MiraTheme.PAGE_TITLE);page.addView(retry);
        retry.setOnClickListener(v->{
            if(waiting&&waitingRequest!=OVERLAY)return;
            try {
                if(failed||batchId.isEmpty()) { ChatCaptureService.cancelProject(this,projectId);batchId=ChatCaptureStore.create(this,projectId).id; }
                failed=false;waiting=false;prepare();
            } catch(RuntimeException e){fail("重新启动失败："+e.getClass().getSimpleName());}
        });
        Button close=new Button(this);close.setText("取消");close.setAllCaps(false);close.setTextColor(MiraTheme.PAGE_TITLE);close.setOnClickListener(v->finish());page.addView(close);
        if(state!=null) { projectId=state.getString("project_id",""); batchId=state.getString("batch_id",""); waiting=state.getBoolean("waiting");waitingRequest=state.getInt("waiting_request",0);failed=state.getBoolean("failed"); }
        else projectId=getIntent().getStringExtra(EXTRA_PROJECT_ID);
        try {
            if(projectId==null||ProjectStore.get(this,projectId)==null) { toast("请先选择有效的工程项目"); finish(); return; }
        } catch(RuntimeException e) { toast("无法读取工程项目，请重新打开应用后重试");finish();return; }
        ChatCaptureStore.Batch latest=ChatCaptureStore.latest(this,projectId);
        if(batchId.isEmpty()&&latest!=null&&ChatCaptureService.isRunning(latest.id)) {
            batchId=latest.id;
            if(!"capturing".equals(latest.status)) {
                handedOff=true;failed=true;
                status.setText("上一轮截图仍在识别或分析，此时不会重新显示截图球。");
                retry.setText("查看分析进度");retry.setOnClickListener(v->{
                    startActivity(new Intent(this,MainActivity.class).putExtra("capture_results",true).putExtra("project_id",projectId));finish();
                });
                return;
            }
            startService(new Intent(this,ChatCaptureService.class).setAction(ChatCaptureService.ACTION_SHOW_BALL).putExtra("batch_id",batchId));
            waitForBall();return;
        }
        if(batchId.isEmpty()) {
            stopService(new Intent(this,ChatCaptureService.class));
            try { batchId=ChatCaptureStore.create(this,projectId).id; }
            catch(RuntimeException e) { toast("无法开始截图，请重新选择项目后重试"); finish(); return; }
        }
        status.setText(waiting?"等待系统授权返回…":"正在检查悬浮显示权限…");
        if(waiting&&waitingRequest==-1)waitForBall();
        else if(failed){ChatCaptureStore.Batch old=ChatCaptureStore.get(this,batchId);status.setText("上次启动未完成：\n"+(old==null?"请重新授权":old.error));retry.setText("重新启动并授权");}
    }

    @Override protected void onResume() {
        super.onResume();resumed=true;
        main.postDelayed(()->{
            if(!resumed||isFinishing()||failed)return;
            if(waiting&&waitingRequest==OVERLAY) {
                if(Settings.canDrawOverlays(this)){waiting=false;askCapture();}
                else {status.setText("尚未允许悬浮显示。请在系统设置中允许后返回，或点「继续授权并启动」。");retry.setEnabled(true);}
            } else if(!booted&&!waiting) {booted=true;prepare();}
        },250);
    }
    @Override protected void onPause(){resumed=false;super.onPause();}

    private void prepare() {
        if(waiting&&waitingRequest!=OVERLAY)return;
        if(!Settings.canDrawOverlays(this)) {
            waiting=true;waitingRequest=OVERLAY;status.setText("请在系统设置中允许「米拉之家输入法」显示在其他应用上层，然后返回本页。");
            try { startActivityForResult(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,Uri.parse("package:"+getPackageName())),OVERLAY); }
            catch(RuntimeException e) { fail("无法打开悬浮窗设置，请在系统设置中允许本应用显示在其他应用上层"); }
            return;
        }
        askCapture();
    }
    private void askCapture() {
        if(waiting&&waitingRequest==CAPTURE)return;
        try {
            MediaProjectionManager manager=(MediaProjectionManager)getSystemService(MEDIA_PROJECTION_SERVICE);
            if(manager==null) { fail("系统不支持屏幕截图授权"); return; }
            waiting=true;waitingRequest=CAPTURE;retry.setEnabled(false);status.setText("悬浮显示已允许，请同意本次屏幕捕获授权。");
            Intent consent=Build.VERSION.SDK_INT>=34
                    ?manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                    :manager.createScreenCaptureIntent();
            startActivityForResult(consent,CAPTURE);
        } catch(RuntimeException e) { fail("无法启动屏幕截图授权，请重试"); }
    }
    @Override protected void onActivityResult(int request,int result,Intent data) {
        super.onActivityResult(request,result,data); waiting=false;
        if(request==OVERLAY) {
            waiting=true;waitingRequest=OVERLAY;
            if(Settings.canDrawOverlays(this)){waiting=false;askCapture();}
            else {status.setText("悬浮窗尚未开启。允许后请返回本页继续启动。");retry.setEnabled(true);}
        } else if(request==CAPTURE) {
            if(result!=RESULT_OK||data==null) { fail("本次屏幕共享未授权，没有截图"); return; }
            if(!ChatCaptureStore.isCurrent(this,batchId)) { finish(); return; }
            Intent service=new Intent(this,ChatCaptureService.class).setAction(ChatCaptureService.ACTION_START)
                    .putExtra("project_id",projectId).putExtra("batch_id",batchId)
                    .putExtra("result_code",result).putExtra("result_data",data);
            try {
                if(Build.VERSION.SDK_INT>=26) startForegroundService(service); else startService(service);
                waitForBall();
            } catch(RuntimeException e) { fail("截图服务未能启动，请重新授权后重试"); }
        }
    }
    private void waitForBall(){
        waiting=true;waitingRequest=-1;retry.setEnabled(false);
        status.setText("授权已完成，正在等待悬浮球实际显示…");
        launchGate.begin(SystemClock.elapsedRealtime());main.removeCallbacks(checkReady);main.post(checkReady);
    }
    private void fail(String message) {
        failed=true;waiting=false;waitingRequest=0;main.removeCallbacks(checkReady);
        try { ChatCaptureStore.update(this,batchId,"error",null,message,null,null,0,0); } catch(RuntimeException ignored) {}
        status.setText("悬浮球未能启动：\n"+message);retry.setText("重新启动并授权");retry.setEnabled(true);
    }
    @Override protected void onSaveInstanceState(Bundle state) {
        state.putString("project_id",projectId); state.putString("batch_id",batchId); state.putBoolean("waiting",waiting);state.putInt("waiting_request",waitingRequest);state.putBoolean("failed",failed); super.onSaveInstanceState(state);
    }
    @Override protected void onDestroy() {
        main.removeCallbacksAndMessages(null);
        if(isFinishing()&&!handedOff&&!batchId.isEmpty()) {
            try {
                ChatCaptureStore.Batch batch=ChatCaptureStore.get(this,batchId);
                if(batch!=null&&!ChatCaptureStore.terminal(batch.status)) {
                    ChatCaptureService.cancelProject(this,projectId);
                    ChatCaptureStore.update(this,batchId,"cancelled",null,"截图准备已取消",null,null,0,0);
                }
            } catch(RuntimeException ignored) {}
        }
        super.onDestroy();
    }
    private int dp(int v) { return Math.round(v*getResources().getDisplayMetrics().density); }
    private void toast(String s) { Toast.makeText(this,s,Toast.LENGTH_LONG).show(); }
}
