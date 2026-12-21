package com.starrim.andriodhajimi.companion;

import android.content.*;
import android.security.keystore.*;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.io.*;
import java.net.URL;
import java.security.KeyStore;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;
import javax.net.ssl.HttpsURLConnection;
import org.json.*;

final class Cloud {
    private static final String ALIAS="hajimi.companion.model.1";
    static SharedPreferences prefs(Context c){return c.getSharedPreferences("hajimi_companion_model",0);}
    static URL check(String url) throws Exception {
        URL u=new URL(url);
        if(!"https".equals(u.getProtocol())||u.getHost().isEmpty()||u.getUserInfo()!=null||u.getQuery()!=null||u.getRef()!=null) throw new IllegalArgumentException();
        u.toURI();
        return u;
    }
    private static SecretKey key(boolean create) throws Exception{
        KeyStore ks=KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if(ks.containsAlias(ALIAS)) return (SecretKey)ks.getKey(ALIAS,null);
        if(!create)throw new IllegalStateException();
        KeyGenerator k=KeyGenerator.getInstance("AES","AndroidKeyStore");
        k.init(new KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_ENCRYPT|KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return k.generateKey();
    }
    static void save(Context c,String url,String name,String token) throws Exception{
        check(url);
        if(name.isEmpty()||token.isEmpty()||token.contains("\n")||token.contains("\r")) throw new IllegalArgumentException();
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE,key(true));
        cipher.updateAAD(url.getBytes(StandardCharsets.UTF_8));
        String data=Base64.encodeToString(cipher.doFinal(token.getBytes(StandardCharsets.UTF_8)),Base64.NO_WRAP);
        prefs(c).edit().putString("url",url).putString("name",name).putString("blob",data)
            .putString("iv",Base64.encodeToString(cipher.getIV(),Base64.NO_WRAP)).apply();
    }
    static void clear(Context c){
        prefs(c).edit().clear().apply();
        try{KeyStore k=KeyStore.getInstance("AndroidKeyStore"); k.load(null); k.deleteEntry(ALIAS);}catch(Exception ignored){}
    }
    static String ask(Context c,String url,String model,String question) throws Exception{
        SharedPreferences p=prefs(c);
        if(!p.getString("url","").equals(url))throw new IllegalStateException();
        HttpsURLConnection h=(HttpsURLConnection)check(url).openConnection();
        try{
            h.setInstanceFollowRedirects(false);
            h.setConnectTimeout(12000);h.setReadTimeout(45000);
            h.setUseCaches(false);h.setDoOutput(true);h.setRequestMethod("POST");
            h.setRequestProperty("Content-Type","application/json; charset=utf-8");
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE,key(false),new GCMParameterSpec(128,Base64.decode(p.getString("iv",""),Base64.NO_WRAP)));
            cipher.updateAAD(url.getBytes(StandardCharsets.UTF_8));
            String token=new String(cipher.doFinal(Base64.decode(p.getString("blob",""),Base64.NO_WRAP)),StandardCharsets.UTF_8);
            h.setRequestProperty("Authorization","Bearer "+token);
            JSONObject m=new JSONObject().put("role","user").put("content",question);
            byte[] body=new JSONObject().put("model",model).put("messages",new JSONArray().put(m)).put("stream",false).toString().getBytes(StandardCharsets.UTF_8);
            h.setFixedLengthStreamingMode(body.length);
            try(OutputStream out=h.getOutputStream()){out.write(body);}
            int status=h.getResponseCode();
            if(status!=200) return "服务返回 HTTP "+status+"，请确认地址、模型和密钥。";
            ByteArrayOutputStream b=new ByteArrayOutputStream();
            try(InputStream in=h.getInputStream()){
                byte[] block=new byte[4096]; int n;
                while((n=in.read(block))!=-1){if(b.size()+n>1048576)throw new IOException(); b.write(block,0,n);}
            }
            return new JSONObject(b.toString("UTF-8")).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content");
        }finally{h.disconnect();}
    }
}
