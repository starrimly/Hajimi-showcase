package com.starrim.andriodhajimi.companion;

import com.starrim.andriodhajimi.R;
import android.app.*;
import android.appwidget.*;
import android.content.*;
import android.os.*;
import android.widget.*;
import java.util.Locale;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;

public class Tile extends AppWidgetProvider {
    static class State {
        int level, cycles;
        String power, temp, free, percent, clock;
        State(Context c) {
            Intent i=c.registerReceiver(null,new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            cycles=i!=null&&Build.VERSION.SDK_INT>=34?i.getIntExtra(BatteryManager.EXTRA_CYCLE_COUNT,-1):-1;
            int n=i==null?-1:i.getIntExtra("level",-1);
            int scale=i==null?100:i.getIntExtra("scale",100);
            level=n<0?-1:n*100/Math.max(1,scale);
            percent=level<0?"—":level+"%";
            temp=i==null||!i.hasExtra("temperature")?"温度未知":String.format(Locale.CHINA,"%.1f°C",i.getIntExtra("temperature",0)/10.0);
            int status=i==null?0:i.getIntExtra("status",0);
            power=status==2?"充电中":status==5?"已充满":status==3?"电池供电":"未在充电";
            free=String.format(Locale.CHINA,"%.1f GiB",new StatFs(Environment.getDataDirectory().getPath()).getAvailableBytes()/1073741824.0);
            clock=LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"));
        }
    }
    static PendingIntent open(Context c,int tab){
        return PendingIntent.getActivity(c,tab,new Intent(c,CompanionActivity.class).putExtra("tab",tab).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
    }
    static void update(Context c) {
        AppWidgetManager mgr=AppWidgetManager.getInstance(c);
        ComponentName component=new ComponentName(c,Tile.class);
        if(mgr.getAppWidgetIds(component).length==0) return;
        State s=new State(c);
        RemoteViews r=new RemoteViews(c.getPackageName(),R.layout.companion_tile);
        r.setTextViewText(R.id.companion_power,s.percent+"    "+s.temp);
        r.setTextViewText(R.id.companion_refresh,s.clock+"   刷新 ↻");
        r.setTextViewText(R.id.companion_space,s.power+"   ·   可用 "+s.free);
        r.setOnClickPendingIntent(R.id.companion_box,open(c,0));
        r.setOnClickPendingIntent(R.id.companion_refresh,PendingIntent.getBroadcast(c,0,new Intent(c,Tile.class).setAction("refresh"),PendingIntent.FLAG_IMMUTABLE));
        mgr.updateAppWidget(component,r);
    }
    @Override public void onUpdate(Context c,AppWidgetManager w,int[] ids){update(c);}
    @Override public void onReceive(Context c,Intent i){
        if("refresh".equals(i.getAction())) update(c);
        else super.onReceive(c,i);
    }
}
