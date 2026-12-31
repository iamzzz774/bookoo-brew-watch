package coffee.bookoo.brew.watch;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Iterator;

/** The phone is authoritative for preset lists. This document carries no commands or credentials. */
final class EquipmentPresets {
    static final String ROW_PREFIX="bookoo-native-equipment-v1-", KIND="bookoo-native-equipment", MT80="BOOKOO MT80";
    static final String PREFERENCES_PREFIX="bookoo-native-equipment-v2-";
    final List<String> drippers, grinders;
    final String lastDripper,lastGrinder;
    final boolean mt80Enabled;
    final String encoded;
    final boolean extended;
    private final JSONObject dripperByProcess,doseTicksByDripper;
    private EquipmentPresets(JSONObject obj) throws JSONException {
        Object version=obj.get("schemaVersion");
        extended=Integer.valueOf(2).equals(version);
        if(obj.length()!=(extended?9:7) || !KIND.equals(obj.get("kind")) || (!extended && !Integer.valueOf(1).equals(version))) throw new JSONException("Unexpected preset schema");
        drippers=list(obj.getJSONArray("dripperPresets"),true);
        ArrayList<String> choices=new ArrayList<>(list(obj.getJSONArray("grinderPresets"),false));
        Object enabled=obj.get("mt80Enabled");
        if(!(enabled instanceof Boolean) || choices.contains(MT80)) throw new JSONException("Unexpected MT80 preset");
        mt80Enabled=(Boolean)enabled;
        if(mt80Enabled) choices.add(MT80);
        grinders=Collections.unmodifiableList(choices);
        lastDripper=selection(obj,"lastDripper",drippers);
        lastGrinder=selection(obj,"lastGrinder",grinders);
        dripperByProcess=extended?obj.getJSONObject("dripperByProcess"):new JSONObject();
        doseTicksByDripper=extended?obj.getJSONObject("doseTicksByDripper"):new JSONObject();
        validatePreferences(dripperByProcess,drippers);
        if(doseTicksByDripper.length()>64) throw new JSONException("Invalid dose count");
        Iterator<String> cups=doseTicksByDripper.keys();
        while(cups.hasNext()) {
            String cup=cups.next();
            Object ticks=doseTicksByDripper.get(cup);
            if(!drippers.contains(cup) || !(ticks instanceof Integer) || (Integer)ticks<2 || (Integer)ticks>200)
                throw new JSONException("Invalid dripper dose");
        }
        encoded=obj.toString();
    }
    boolean needsBeanProcess() { return dripperByProcess.length()!=0; }
    String preferredDripper(String process) { return dripperByProcess.optString(process,null); }
    int preferredDoseTicks(String dripper) { return doseTicksByDripper.optInt(dripper,0); }
    boolean sameEquipment(EquipmentPresets other) {
        return drippers.equals(other.drippers) && grinders.equals(other.grinders)
            && java.util.Objects.equals(lastDripper,other.lastDripper)
            && java.util.Objects.equals(lastGrinder,other.lastGrinder) && mt80Enabled==other.mt80Enabled;
    }
    static boolean validProcess(String name) {
        if(name.length()>80 || name.trim().isEmpty()) return false;
        for(int i=0;i<name.length();i++) {
            char c=name.charAt(i);
            if(Character.isISOControl(c) || Character.isLowSurrogate(c)) return false;
            if(Character.isHighSurrogate(c) && (++i==name.length() || !Character.isLowSurrogate(name.charAt(i)))) return false;
        }
        return true;
    }
    private static void validatePreferences(JSONObject map,List<String> drippers) throws JSONException {
        if(map.length()>64) throw new JSONException("Invalid preferences count");
        Iterator<String> keys=map.keys();
        while(keys.hasNext()) {
            String name=keys.next();
            if(!validProcess(name)) throw new JSONException("Invalid process name");
            Object value=map.get(name);
            if(!drippers.contains(value))
                throw new JSONException("Invalid process preference");
        }
    }
    static EquipmentPresets from(JSONObject obj) throws IOException {
        try { return new EquipmentPresets(obj); }
        catch(JSONException | RuntimeException invalid) { throw new IOException("Invalid equipment preset snapshot"); }
    }
    private static List<String> list(JSONArray values,boolean required) throws JSONException {
        if(values.length()>64 || (required && values.length()==0)) throw new JSONException("Invalid preset count");
        ArrayList<String> out=new ArrayList<>();
        HashSet<String> seen=new HashSet<>();
        for(int n=0;n<values.length();n++) {
            Object it=values.get(n);
            if(!(it instanceof String)) throw new JSONException("Invalid preset name");
            String s=(String)it;
            if(s.length()>80 || s.trim().isEmpty() || !seen.add(s)) throw new JSONException("Invalid preset name");
            for(int c=0;c<s.length();c++) if(Character.isISOControl(s.charAt(c))) throw new JSONException("Invalid preset characters");
            out.add(s);
        }
        return Collections.unmodifiableList(out);
    }
    private static String selection(JSONObject obj,String field,List<String> options) throws JSONException {
        Object raw=obj.get(field);
        if(raw==JSONObject.NULL) return null;
        if(!(raw instanceof String) || !options.contains(raw)) throw new JSONException("Unknown preset selection");
        return (String)raw;
    }
}
