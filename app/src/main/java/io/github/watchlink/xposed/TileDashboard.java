package io.github.watchlink.xposed;

import android.app.Activity;
import android.content.*;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.*;
import android.widget.*;
import io.github.watchlink.healthsync.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.Map;

/** Activity-local view, created only for the authenticated virtual watch session. */
final class TileDashboard {
    private static final String TAG="watchlink.tile.dashboard";
    private final Activity a;
    private final boolean dark;
    private final int ink,muted,accent,surface;
    private final LinearLayout body;
    private int dp(int n) { return Math.round(n*a.getResources().getDisplayMetrics().density); }
    private TextView text(String label,int size,int color) {
        TextView t=new TextView(a);
        t.setText(label);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER_VERTICAL);
        t.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
        return t;
    }
    private LinearLayout card() {
        LinearLayout row=new LinearLayout(a);
        row.setOrientation(LinearLayout.VERTICAL);
        var bg=new GradientDrawable();
        bg.setColor(surface);
        bg.setCornerRadius(dp(19));
        row.setBackground(bg);
        row.setPadding(dp(18),dp(13),dp(18),dp(13));
        var lp=new LinearLayout.LayoutParams(-1,-2);
        lp.bottomMargin=dp(9);
        body.addView(row,lp);
        return row;
    }
    static void remove(Activity activity) {
        ViewGroup root=activity.findViewById(android.R.id.content);
        if (root==null) return;
        View old=root.findViewWithTag(TAG);
        if (old instanceof DashboardScroll scroll) {
            root.removeView(scroll);
            scroll.prior.forEach(View::setImportantForAccessibility);
        }
    }
    private static final class DashboardScroll extends ScrollView {
        final Map<View,Integer> prior=new java.util.IdentityHashMap<>();
        DashboardScroll(Activity activity) { super(activity); }
    }
    TileDashboard(Activity activity,String name,String image,Bundle data,Map<String,String> metrics,
                  String layout,Runnable openHealth) {
        a=activity;
        dark=(a.getResources().getConfiguration().uiMode&48)==32;
        ink=dark?0xfff6f7fa:0xff182127;
        muted=dark?0xffb2bec6:0xff546269;
        surface=dark?0xff202529:0xffffffff;
        accent=dark?0xff6edac0:0xff00765e;
        DashboardScroll scroll=new DashboardScroll(a);
        scroll.setTag(TAG);
        scroll.setClickable(true);
        scroll.setBackgroundColor(dark?0xff101416:0xfff1f4f5);
        scroll.setOnApplyWindowInsetsListener((v,insets)->{
            var bars=insets.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());
            v.setPadding(bars.left,bars.top,bars.right,bars.bottom);
            return insets;
        });
        body=new LinearLayout(a);
        body.setPadding(dp(16),dp(8),dp(16),dp(20));
        body.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(body,new ScrollView.LayoutParams(-1,-2));
        var back=text("‹  返回",17,accent);
        back.setOnClickListener(v->a.finish());
        body.addView(back,-1,dp(48));
        var header=card();
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        if (!image.isEmpty()) {
            var icon=new ImageView(a);
            icon.setImageURI(android.net.Uri.fromFile(new java.io.File(image)));
            icon.setPadding(0,0,dp(12),0);
            header.addView(icon,dp(76),dp(76));
        }
        var title=new LinearLayout(a);
        title.setOrientation(LinearLayout.VERTICAL);
        header.addView(title);
        title.addView(text(name,20,ink));
        int level=data.getInt("battery",-1);
        title.addView(text((data.getBoolean("connected")?"已连接":"未连接")+
                (level<0?"":"   ·   "+level+"%")+(data.getBoolean("charging")?"   充电中":""),15,accent));
        for (var item:PanelLayout.parse(layout)) {
            if (!item.visible()) continue;
            var box=card();
            String key=item.key();
            if (key.equals("battery")) {
                box.addView(text(item.title(),16,ink));
                curve(box,data);
                continue;
            }
            var row=new LinearLayout(a);
            row.setGravity(Gravity.CENTER_VERTICAL);
            box.addView(row);
            row.addView(text(item.title(),16,ink),new LinearLayout.LayoutParams(0,-2,1));
            boolean known=metrics.containsKey(key);
            row.addView(text(metrics.getOrDefault(key,"暂无数据"),known?20:15,known?accent:muted));
            if (known) box.addView(text("华为运动健康  ·  "+metrics.getOrDefault(key+"Time","今日汇总"),12,muted));
        }
        action("打开 OPPO 健康",openHealth);
        action("打开华为运动健康",()->{
            try {
                Intent launch=a.getPackageManager().getLaunchIntentForPackage(HealthSyncConfig.HUAWEI);
                if (launch!=null) { a.startActivity(launch); a.finish(); return; }
            } catch (RuntimeException ignored) {}
            Toast.makeText(a,"无法打开华为运动健康",Toast.LENGTH_SHORT).show();
        });
        ViewGroup root=a.findViewById(android.R.id.content);
        remove(a);
        root.addView(scroll,-1,-1);
        for (int i=0;i<root.getChildCount();i++) {
            var child=root.getChildAt(i);
            if (child!=scroll) {
                scroll.prior.put(child,child.getImportantForAccessibility());
                child.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            }
        }
        scroll.requestApplyInsets();
    }
    private void action(String label,Runnable launch) {
        var button=card();
        button.setMinimumHeight(dp(56));
        button.setGravity(Gravity.CENTER_VERTICAL);
        button.addView(text(label+"   ›",16,accent));
        button.setOnClickListener(v->launch.run());
    }
    private void curve(LinearLayout box,Bundle data) {
        long[] points=data.getLongArray("curve");
        if (points!=null && points.length>=2) {
            long start=points[0]/128, end=points[points.length-1]/128;
            box.addView(new View(a) {
                final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
                @Override protected void onDraw(Canvas c) {
                    float width=getWidth()-dp(39),height=getHeight()-dp(24);
                    p.setTextSize(dp(11));
                    for (int i=0;i<=2;i++) {
                        float y=dp(12)+height*i/2;
                        p.setColor(muted);
                        c.drawText((100-i*50)+"%",0,y+dp(4),p);
                        p.setAlpha(45);
                        c.drawLine(dp(35),y,getWidth(),y,p);
                    }
                    p.setColor(accent);
                    p.setStrokeWidth(dp(2));
                    float x0=0,y0=0;
                    for (long sample:points) {
                        float x=dp(35)+width*(sample/128-start)/Math.max(1,end-start);
                        float y=dp(12)+height*(100-sample%128)/100;
                        if (x0!=0) c.drawLine(x0,y0,x,y,p);
                        c.drawCircle(x,y,dp(2),p);
                        x0=x; y0=y;
                    }
                }
            },-1,dp(112));
            var fmt=DateTimeFormatter.ofPattern("MM/dd HH:mm").withZone(ZoneId.systemDefault());
            box.addView(text(fmt.format(Instant.ofEpochMilli(start))+"  —  "+fmt.format(Instant.ofEpochMilli(end)),12,muted));
        } else box.addView(text("等待更多电量记录",14,muted));
        long end=data.getLong("end"),now=System.currentTimeMillis();
        int level=data.getInt("level",-1);
        String status="尚未观察到充电结束";
        if (data.getBoolean("charging")) status="正在充电";
        else if (data.getBoolean("pendingUnplug")) status="等待确认充电状态";
        else if (end>0 && now>=end) {
            long mins=(now-end)/60000;
            status="上次充电"+(level>=0?"至 "+level+"%":"结束")+"后已使用约\n"+
                    mins/1440+" 天 "+mins/60%24+" 小时 "+mins%60+" 分钟";
        }
        box.addView(text(status,15,accent));
    }
}
