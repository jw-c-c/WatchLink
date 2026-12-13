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
    private LinearLayout card(LinearLayout parent,boolean half) {
        LinearLayout row=new LinearLayout(a);
        row.setOrientation(LinearLayout.VERTICAL);
        var bg=new GradientDrawable();
        bg.setColor(surface);
        bg.setCornerRadius(dp(19));
        row.setBackground(bg);
        row.setPadding(dp(18),dp(13),dp(18),dp(13));
        var lp=new LinearLayout.LayoutParams(half?0:-1,-2,half?1:0);
        if (half && parent.getChildCount()>0) lp.leftMargin=dp(9);
        lp.bottomMargin=dp(9);
        parent.addView(row,lp);
        return row;
    }
    static void remove(LinearLayout root) {
        for (int i=root.getChildCount()-1;i>=0;i--)
            if (TAG.equals(root.getChildAt(i).getTag())) root.removeViewAt(i);
    }
    TileDashboard(Activity activity,LinearLayout root,Bundle data,Map<String,String> metrics,
                  String layout,boolean authorized) {
        a=activity;
        dark=(a.getResources().getConfiguration().uiMode&48)==32;
        ink=dark?0xfff6f7fa:0xff182127;
        muted=dark?0xffb2bec6:0xff546269;
        surface=dark?0xff202529:0xffffffff;
        accent=dark?0xff6edac0:0xff00765e;
        body=new LinearLayout(a);
        body.setTag(TAG);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(10),dp(8),dp(10),0);
        LinearLayout pair=null;
        boolean wide=a.getResources().getConfiguration().screenWidthDp>=360
                && a.getResources().getConfiguration().fontScale<=1.15f;
        int index=0;
        int[] colors=dark?new int[]{0xff86dfba,0xffffad76,0xffb1acff,0xffff909a,0xff82caff,0xffdbafff}
                :new int[]{0xff007855,0xffb24e0d,0xff6151ba,0xffc13452,0xff1769ac,0xff8945ac};
        for (var item:PanelLayout.parse(layout)) {
            if (!item.visible()) continue;
            String key=item.key();
            if (key.equals("battery")) {
                pair=null;
                var box=card(body,false);
                box.addView(text(item.title(),16,ink));
                curve(box,data);
                continue;
            }
            if (pair==null || pair.getChildCount()==2 || !wide) {
                pair=new LinearLayout(a);
                body.addView(pair,-1,-2);
            }
            var box=card(pair,wide);
            int color=colors[index++%colors.length];
            box.addView(text(item.title(),15,color));
            boolean known=metrics.containsKey(key);
            String value=metrics.getOrDefault(key,authorized?"暂无数据":"未开启健康同步");
            box.addView(text(value,known?(value.length()>9?16:21):14,known?ink:muted));
            box.addView(text(metrics.getOrDefault(key+"Time",known?"今日汇总":"OPPO 健康"),12,muted));
        }
        var button=new LinearLayout(a);
        button.setTag(TAG);
        button.setMinimumHeight(dp(56));
        button.setGravity(Gravity.CENTER_VERTICAL);
        button.setPadding(dp(22),0,dp(22),0);
        button.addView(text("打开华为运动健康   ›",16,accent));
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
