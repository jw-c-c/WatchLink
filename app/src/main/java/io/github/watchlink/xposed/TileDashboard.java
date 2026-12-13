package io.github.watchlink.xposed;

import android.app.Activity;
import android.content.*;
import android.graphics.*;
import java.lang.reflect.Constructor;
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
    static final String ROW="com.heytap.sporthealth.blib.weiget.ItemSettingListAutoShapeCard";
    private final int muted,accent;
    private final Constructor<? extends View> factory;
    private final Context theme;
    private int dp(int n) { return Math.round(n*a.getResources().getDisplayMetrics().density); }

    private View row(String title,String summary) {
        try {
            return factory.newInstance(theme,title,summary,true);
        } catch (ReflectiveOperationException e) { throw new IllegalStateException("Panel row unavailable",e); }
    }
    static void remove(LinearLayout root) {
        for (int i=root.getChildCount()-1;i>=0;i--)
            if (TAG.equals(root.getChildAt(i).getTag())) root.removeViewAt(i);
    }
    TileDashboard(Activity activity,LinearLayout root,Bundle data,Map<String,String> metrics,
                  String layout,boolean authorized,Constructor<? extends View> factory) {
        a=activity;
        this.factory=factory;
        theme=root.getContext();
        boolean dark=(a.getResources().getConfiguration().uiMode&48)==32;
        muted=dark?0xffb2bec6:0xff546269;
        accent=dark?0xff6edac0:0xff00765e;
        var body=new LinearLayout(theme);
        body.setTag(TAG);
        body.setOrientation(LinearLayout.VERTICAL);
        for (var item:PanelLayout.parse(layout)) {
            if (!item.visible()) continue;
            String key=item.key();
            if (key.equals("battery")) {
                curve(body,data);
                continue;
            }
            String value=metrics.get(key);
            String summary=!authorized?"未开启健康同步":value==null?
                    metrics.getOrDefault("status","暂无记录"):value+"  ·  "+metrics.getOrDefault(key+"Time","今日汇总");
            body.addView(row(item.title(),summary),-1,-2);
        }
        var button=row("华为运动健康应用","打开华为运动健康");
        button.setTag(TAG);
        try {
            var jump=factory.getDeclaringClass().getDeclaredMethod("e",factory.getDeclaringClass());
            if (java.lang.reflect.Modifier.isStatic(jump.getModifiers()) && jump.getReturnType()==void.class)
                jump.invoke(null,button);
        } catch (ReflectiveOperationException ignored) {}
        button.setOnClickListener(v->{
            try {
                Intent launch=a.getPackageManager().getLaunchIntentForPackage(HealthSyncConfig.HUAWEI);
                if (launch!=null) { a.startActivity(launch); a.finish(); return; }
            } catch (RuntimeException ignored) {}
            Toast.makeText(a,"无法打开华为运动健康",Toast.LENGTH_SHORT).show();
        });
        root.addView(body,0,new LinearLayout.LayoutParams(-1,-2));
        root.addView(button,new LinearLayout.LayoutParams(-1,-2));
    }
    private void curve(LinearLayout box,Bundle data) {
        long[] points=data.getLongArray("curve");
        View title=row("手表耗电曲线",usage(data));
        box.addView(title,-1,-2);
        if (points!=null && points.length>=2) {
            long start=points[0]/128, end=points[points.length-1]/128;
            View chart=new View(theme) {
                final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
                @Override protected void onDraw(Canvas c) {
                    float width=getWidth()-dp(39),height=getHeight()-dp(42);
                    var fmt=DateTimeFormatter.ofPattern("MM/dd HH:mm").withZone(ZoneId.systemDefault());
                    String left=fmt.format(Instant.ofEpochMilli(start)),right=fmt.format(Instant.ofEpochMilli(end));
                    p.setTextSize(dp(11));
                    for (int i=0;i<=2;i++) {
                        float y=dp(12)+height*i/2;
                        p.setColor(muted);
                        c.drawText((100-i*50)+"%",0,y+dp(4),p);
                        p.setAlpha(45);
                        c.drawLine(dp(35),y,getWidth(),y,p);
                    }
                    p.setColor(muted);
                    c.drawText(left,0,getHeight()-dp(4),p);
                    c.drawText(right,getWidth()-p.measureText(right),getHeight()-dp(4),p);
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
            };
            chart.setContentDescription("手表电量历史");
            var params=new LinearLayout.LayoutParams(-1,dp(112));
            params.setMargins(dp(24),0,dp(24),dp(8));
            box.addView(chart,params);
        }
    }
    private String usage(Bundle data) {
        long end=data.getLong("end"),now=System.currentTimeMillis();
        int level=data.getInt("level",-1);
        String status="尚未观察到充电结束";
        if (data.getBoolean("charging")) status="正在充电";
        else if (data.getBoolean("pendingUnplug")) status="等待确认充电状态";
        else if (end>0 && now>=end) {
            long mins=(now-end)/60000;
            status="上次充电"+(level>=0?"至 "+level+"%":"结束")+"后已使用约 "+
                    mins/1440+" 天 "+mins/60%24+" 小时 "+mins%60+" 分钟";
        }
        return status;
    }
}
