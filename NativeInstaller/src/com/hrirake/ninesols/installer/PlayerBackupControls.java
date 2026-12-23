package com.hrirake.ninesols.installer;

import java.io.*;
import java.nio.*;
import java.nio.charset.*;
import java.util.*;
import org.json.*;

/** Bounded validation of the existing layout schema and InControl BIND v1/v2. */
final class PlayerBackupControls {
    static void check(boolean b,String message)throws IOException {PlayerBackupArchive.require(b,message);}
    static void validateLayouts(JSONObject root)throws Exception {
        check(root.get("version") instanceof Integer&&root.getInt("version")==1,"Unsupported touch layout version.");
        JSONArray layouts=root.getJSONArray("layouts");check(layouts.length()>0&&layouts.length()<=24,"Invalid layout count.");
        Set<String> ids=new HashSet<>();
        for(int i=0;i<layouts.length();i++){
            JSONObject layout=layouts.getJSONObject(i);
            check(layout.get("id") instanceof String,"Invalid layout ID type.");
            check(!layout.has("name")||layout.get("name") instanceof String,"Invalid layout name type.");
            String id=layout.getString("id");
            check(!id.trim().isEmpty()&&id.length()<=80&&ids.add(id),"Invalid or duplicate layout ID.");
            finite(layout,"opacity",0,1);JSONArray controls=layout.getJSONArray("controls");
            check(controls.length()<=32,"Invalid control count.");Set<Integer> found=new HashSet<>();
            for(int n=0;n<controls.length();n++){
                JSONObject item=controls.getJSONObject(n);Object raw=item.get("control");
                check(raw instanceof Integer,"Invalid control type.");int control=(Integer)raw;
                check(control>=0&&control<16&&found.add(control),"Invalid or duplicate control.");
                finite(item,"x",0,1);finite(item,"y",0,1);finite(item,"width",.045,.95);
                finite(item,"height",.045,.95);finite(item,"opacity",0,1);
                check(!item.has("enabled")||item.get("enabled") instanceof Boolean,"Invalid control enabled value.");
            }
        }
        check(root.get("activeId") instanceof String&&ids.contains(root.getString("activeId")),"Active layout is missing.");
    }
    static void finite(JSONObject object,String key,double min,double max)throws Exception {
        Object value=object.get(key);check(value instanceof Number,"Invalid layout number.");
        double n=((Number)value).doubleValue();
        check(!Double.isNaN(n)&&!Double.isInfinite(n)&&n>=min-1e-6&&n<=max+1e-6,"Invalid layout range.");
    }
    static final Set<String> ACTIONS=new HashSet<>(Arrays.asList(
        "MouseMoved","MoveLeft","MoveRight","MoveUp","MoveDown","Map","ESC","DebugBoost","DebugSkip",
        "CancelMouse","CameraUp","CameraDown","CameraRight","CameraLeft","Attack","TreePower","Jump","Heal",
        "Hack","Invincible","FooAttack","Dodge","WeaponAttack","Drone","Parry","NextItem","PreviousItem"));
    static void validateBindings(String text)throws Exception {
        check(text.length()<=PlayerBackupArchive.MAX_CONTROLS,"Mapping too large.");
        ByteBuffer b=ByteBuffer.wrap(android.util.Base64.decode(text,android.util.Base64.DEFAULT)).order(ByteOrder.LITTLE_ENDIAN);
        check(b.remaining()>=10&&b.getInt()==0x444e4942,"Not an InControl mapping.");
        int version=b.getShort()&65535;check(version==1||version==2,"Unsupported mapping version.");
        int count=b.getInt();check(count>0&&count<=64,"Invalid mapping action count.");Set<String> seen=new HashSet<>();
        for(int i=0;i<count;i++){
            String name=string(b);check(ACTIONS.contains(name)&&seen.add(name),"Unknown or duplicate mapped action.");
            int bindings=b.getInt();check(bindings>=0&&bindings<=64,"Invalid binding count.");
            for(int n=0;n<bindings;n++){
                int type=b.getInt();
                if(type==0)continue;
                if(type==1||type==3){int control=b.getInt();check(control>=0&&control<4096,"Invalid control.");}
                else if(type==2){
                    int keys=b.getInt();check(keys>=0&&keys<=8,"Invalid key combination.");b.getLong();
                    if(version==2){int excluded=b.getInt();check(excluded>=0&&excluded<=8,"Invalid excluded keys.");b.getLong();}
                }else if(type==4){b.getInt();int range=b.getInt();check(range>=0&&range<=16,"Invalid axis range.");}
                else throw new IOException("Unsupported binding type.");
            }
        }
        check(!b.hasRemaining(),"Trailing mapping data.");
    }
    static String string(ByteBuffer b)throws Exception {
        int length=0,shift=0,part;
        do{check(shift<35,"Invalid mapping string.");part=b.get()&255;length|=(part&127)<<shift;shift+=7;}while((part&128)!=0);
        check(length>0&&length<=80&&length<=b.remaining(),"Invalid action name.");
        byte[] data=new byte[length];b.get(data);
        return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data)).toString();
    }
}
