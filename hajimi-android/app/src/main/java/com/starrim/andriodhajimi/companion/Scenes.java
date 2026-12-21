package com.starrim.andriodhajimi.companion;

import com.starrim.andriodhajimi.R;
import android.app.*;
import android.bluetooth.*;
import android.content.*;
import android.media.AudioManager;
import android.os.Build;
import java.time.*;
import java.time.format.DateTimeFormatter;

public class Scenes extends BroadcastReceiver {
    static final String[] TITLES={"睡觉","出门","回家","耳机连接","手表连接"};
    static final String[] TIMES={"23:30","08:00","18:30"};
    static final String[] MSG={"放下手机，今晚好好休息","带好钥匙、手机和耳机","休息一下，给随身设备补电","已连接耳机，享受音乐吧","手表已连接，记得同步运动数据"};
    static SharedPreferences prefs(Context c){return c.getSharedPreferences("hajimi_companion_scenes",0);}
    static boolean on(Context c,int id){return prefs(c).getBoolean("on"+id,false);}
    static String time(Context c,int id){return prefs(c).getString("time"+id,TIMES[id]);}
    static boolean allowed(Context c,String p){
        if("BLUETOOTH_CONNECT".equals(p) && Build.VERSION.SDK_INT<31) p="BLUETOOTH";
        return c.checkSelfPermission("android.permission."+p)==0;
    }
    static boolean canNotify(Context c){
        NotificationManager nm=c.getSystemService(NotificationManager.class);
        NotificationChannel ch=nm.getNotificationChannel("hajimi_companion_reminders");
        return nm.areNotificationsEnabled()&&(ch==null||ch.getImportance()!=0);
    }
    static long next(LocalTime time,ZonedDateTime now) {
        ZonedDateTime t=now.toLocalDate().atTime(time).atZone(now.getZone());
        if(!t.isAfter(now)) t=now.toLocalDate().plusDays(1).atTime(time).atZone(now.getZone());
        return t.toInstant().toEpochMilli();
    }
    static void schedule(Context c,int id){
        if(id<0||id>=3) return;
        AlarmManager mgr=c.getSystemService(AlarmManager.class);
        PendingIntent event=PendingIntent.getBroadcast(c,id,new Intent(c,Scenes.class).setAction("clock").putExtra("id",id),
            PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
        mgr.cancel(event);
        if(on(c,id)){
            long when=next(LocalTime.parse(time(c,id)),ZonedDateTime.now());
            mgr.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,when,event);
        }
    }
    static String execute(Context c,int id){
        SharedPreferences p=prefs(c);
        String msg=p.getString("msg"+id,MSG[id]);
        String result=msg;
        int target=p.getInt("vol"+id,-1);
        if(target>=0){
            AudioManager a=c.getSystemService(AudioManager.class);
            try{
                if(a.isVolumeFixed()) throw new IllegalStateException();
                int old=a.getStreamVolume(3);
                int maximum=a.getStreamMaxVolume(3);
                int requested=Math.round(maximum*target/100f);
                if(old!=requested){
                    a.setStreamVolume(3,requested,0);
                    int v=a.getStreamVolume(3);
                    if(v!=old) p.edit().putInt("previous",old).putInt("after",v).putLong("undoUntil",System.currentTimeMillis()+300000L).apply();
                    result+=" · 媒体音量 "+v+"/"+maximum;
                }else result+=" · 音量已符合设置";
            }catch(RuntimeException e){result+=" · 系统未允许调节音量";}
        }
        String line=LocalDateTime.now().format(DateTimeFormatter.ofPattern("MM/dd HH:mm"))+"  "+TITLES[id]+"  "+result;
        p.edit().putString("last",line).apply();
        if(canNotify(c)){
            NotificationManager n=c.getSystemService(NotificationManager.class);
            n.createNotificationChannel(new NotificationChannel("hajimi_companion_reminders","日常场景",NotificationManager.IMPORTANCE_DEFAULT));
            Notification no=new Notification.Builder(c,"hajimi_companion_reminders").setSmallIcon(R.drawable.companion_glyph)
                .setContentTitle(TITLES[id]).setContentText(result).setAutoCancel(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE).setContentIntent(Tile.open(c,id>=3?2:1)).build();
            try{n.notify("hajimi_companion",id,no);}catch(SecurityException ignored){}
        }
        return result;
    }
    static String undo(Context c){
        SharedPreferences p=prefs(c);
        AudioManager a=c.getSystemService(AudioManager.class);
        int v=p.getInt("previous",-1);
        if(v<0||p.getLong("undoUntil",0)<System.currentTimeMillis()||a.getStreamVolume(3)!=p.getInt("after",-1))
            return "音量已变化或超过 5 分钟";
        try {
            a.setStreamVolume(3,v,0);
            p.edit().remove("previous").remove("undoUntil").apply();
            return a.getStreamVolume(3)==v?"已恢复上次音量":"系统未应用上次音量";
        }catch(RuntimeException e){return "系统未允许恢复音量";}
    }
    @Override public void onReceive(Context c,Intent i) {
        int id=i.getIntExtra("id",-1);
        if("clock".equals(i.getAction())){
            if(id>=0&&id<3&&on(c,id)){schedule(c,id); execute(c,id);}
        }else for(int j=0;j<3;j++) schedule(c,j);
    }
    public static class Connected extends BroadcastReceiver {
        @Override public void onReceive(Context c,Intent i) {
            if(!BluetoothDevice.ACTION_ACL_CONNECTED.equals(i.getAction())||!allowed(c,"BLUETOOTH_CONNECT"))return;
            if(!on(c,3)&&!on(c,4))return;
            BluetoothDevice dev=i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            if(dev==null) return;
            try {
                if(dev.getBondState()!=BluetoothDevice.BOND_BONDED)return;
                SharedPreferences p=prefs(c);
                for(int j=3;j<5;j++) if(on(c,j)&&dev.getAddress().equals(p.getString("device"+j,""))){
                    long now=System.currentTimeMillis(),then=p.getLong("last"+j,0);
                    if(now-then>=60000||now<then){p.edit().putLong("last"+j,now).apply(); execute(c,j);}
                }
            }catch(SecurityException ignored){}
        }
    }
}
