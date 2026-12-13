package io.github.watchlink.xposed;

import android.app.Activity;
import android.content.*;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.RelativeSizeSpan;
import android.util.TypedValue;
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
    private final int muted,accent,ink,surface,gap;
    private final float radius;
    private final boolean dark;
    private final int scale;
    private final Constructor<? extends View> factory;
    private final Context theme;
    private int dp(int n) { return Math.round(n*a.getResources().getDisplayMetrics().density); }

    private int themeValue(String name,int fallback,boolean dimension) {
        int id=theme.getResources().getIdentifier(name,"attr",theme.getPackageName());
        if (id==0) return fallback;
        var values=theme.obtainStyledAttributes(new int[]{id});
        try {
            if (dimension) return values.getDimensionPixelSize(0,fallback);
            int color=values.getColor(0,fallback);
            return Color.alpha(color)>0 ? color : fallback;
        } catch (RuntimeException invalid) { return fallback; }
        finally { values.recycle(); }
    }
    private void style(LinearLayout box) {
        var bg=new GradientDrawable();
        bg.setColor(surface);
        bg.setCornerRadius(radius);
        box.setBackground(bg);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setForceDarkAllowed(false);
        box.setPadding(dp(16),dp(15),dp(16),dp(15));
    }
    private TextView label(CharSequence text,int size,int color) {
        var view=new TextView(theme);
        view.setText(text);
        view.setTextColor(color);
        view.setTextSize(size);
        view.setIncludeFontPadding(false);
        view.setGravity(Gravity.CENTER_VERTICAL);
        view.setMaxLines(1);
        view.setAutoSizeTextTypeUniformWithConfiguration(10,size,1,TypedValue.COMPLEX_UNIT_SP);
        return view;
    }
    private static final class MetricPair extends LinearLayout {
        private final int gap,inset,scale;
        MetricPair(Context theme,int gap,int inset,int scale) {
            super(theme);
            this.gap=gap;
            this.inset=inset;
            this.scale=scale;
            setBaselineAligned(false);
        }
        @Override protected void onMeasure(int width,int height) {
            int full=MeasureSpec.getSize(width);
            int side=PanelLayout.side(full,gap,inset,scale);
            int left=Math.max(0,(full-2*side-gap)/2);
            int right=Math.max(0,full-2*side-gap-left);
            if (left!=getPaddingLeft() || right!=getPaddingRight()) setPadding(left,0,right,0);
            super.onMeasure(width,height);
        }
    }

    private static final class Square extends LinearLayout {
        Square(Context context) { super(context); }
        @Override protected void onMeasure(int width,int height) {
            if (MeasureSpec.getMode(width)==MeasureSpec.EXACTLY && MeasureSpec.getSize(width)>0)
                height=MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(width),MeasureSpec.EXACTLY);
            super.onMeasure(width,height);
        }
    }
    private Square metric(PanelLayout item,Map<String,String> metrics,boolean authorized) {
        String key=item.key();
        String resource=switch(key) {
            case "steps" -> "health_icon_step";
            case "kcal" -> "health_hrv_ach_calories_icon";
            case "oxygen" -> "health_icon_spo2";
            default -> "health_icon_"+key;
        };
        int color=switch(key) {
            case "steps" -> dark?0xff65dfb0:0xff00865d;
            case "kcal" -> dark?0xffffa060:0xffc8580c;
            case "sleep" -> dark?0xffb4a1ff:0xff7253cd;
            case "heart" -> dark?0xffff8594:0xffd6324e;
            case "oxygen" -> dark?0xffff87b3:0xffc92a67;
            default -> dark?0xff61dbc4:0xff008376;
        };
        var tile=new Square(theme);
        style(tile);
        int pad=dp(Math.round(14.4f*PanelLayout.scale(scale)/100f));
        tile.setPadding(pad,pad,pad,pad);
        var header=new LinearLayout(theme);
        header.setGravity(Gravity.CENTER_VERTICAL);
        int icon=theme.getResources().getIdentifier(resource,"drawable",theme.getPackageName());
        if (icon!=0) try {
            var image=new ImageView(theme);
            image.setImageResource(icon);
            var params=new LinearLayout.LayoutParams(dp(20),dp(20));
            params.setMarginEnd(dp(6));
            header.addView(image,params);
        } catch (RuntimeException ignored) {}
        var name=label(item.title(),15,ink);
        name.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
        header.addView(name,new LinearLayout.LayoutParams(0,-1,1));
        tile.addView(header,-1,dp(22));
        String value=authorized?metrics.get(key):null;
        var styled=new SpannableString(value==null?"—":value);
        var units=java.util.regex.Pattern.compile("[^0-9]+").matcher(styled);
        while (units.find()) styled.setSpan(new RelativeSizeSpan(0.55f),units.start(),units.end(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        var number=label(styled,34,value==null?muted:color);
        number.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
        tile.addView(number,new LinearLayout.LayoutParams(-1,0,1));
        String note=!authorized?"未开启健康同步":value==null?metrics.getOrDefault("status","暂无记录"):
                metrics.getOrDefault(key+"Time","今日汇总");
        var caption=label(note,13,muted);
        caption.setMaxLines(value==null?2:1);
        tile.addView(caption,-1,dp(value==null?28:18));
        return tile;
    }
    private LinearLayout.LayoutParams spaced() {
        var params=new LinearLayout.LayoutParams(-1,-2);
        params.bottomMargin=gap;
        return params;
    }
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
                  String layout,boolean authorized,Constructor<? extends View> factory,int scale) {
        this.scale=PanelLayout.scale(scale);
        a=activity;
        this.factory=factory;
        theme=root.getContext();
        dark=(a.getResources().getConfiguration().uiMode&48)==32;
        muted=dark?0xffb2bec6:0xff546269;
        accent=dark?0xff6edac0:0xff00765e;
        gap=dp(12);
        surface=themeValue("couiColorCardBackground",dark?0xff242426:Color.WHITE,false);
        radius=themeValue("couiCardRadius",dp(20),true);
        ink=dark?0xfff4f4f5:0xff202124;
        int marginId=theme.getResources().getIdentifier("coui_preference_card_margin_horizontal","dimen",theme.getPackageName());
        int inset=marginId==0?dp(16):theme.getResources().getDimensionPixelSize(marginId);
        var body=new LinearLayout(theme);
        body.setTag(TAG);
        body.setOrientation(LinearLayout.VERTICAL);
        for (var items:PanelLayout.rows(layout)) {
            boolean chart=items.get(0).key().equals("battery");
            var line=chart?new LinearLayout(theme):new MetricPair(theme,gap,inset,this.scale);
            var bounds=spaced();
            if (chart) {
                bounds.setMarginStart(inset);
                bounds.setMarginEnd(inset);
                style(line);
                curve(line,data);
            } else {
                line.setWeightSum(2);
                for (int i=0;i<items.size();i++) {
                    var params=new LinearLayout.LayoutParams(0,-2,1);
                    if (i==0) params.setMarginEnd(gap);
                    line.addView(metric(items.get(i),metrics,authorized),params);
                }
            }
            body.addView(line,bounds);
        }
        var button=row("华为运动健康应用","打开华为运动健康");
        // OPPO derives the corner shape from the row's index and sibling count on attach.
        var standalone=new FrameLayout(theme);
        standalone.setTag(TAG);
        standalone.addView(button,-1,-2);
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
        var params=new LinearLayout.LayoutParams(-1,-2);
        params.topMargin=gap;
        root.addView(standalone,params);
    }
    private void curve(LinearLayout box,Bundle data) {
        long[] points=data.getLongArray("curve");
        var title=label("手表耗电曲线",16,ink);
        title.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
        box.addView(title,-1,dp(24));
        var status=label(usage(data),13,muted);
        status.setMaxLines(2);
        box.addView(status,-1,-2);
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
            params.topMargin=dp(8);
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
