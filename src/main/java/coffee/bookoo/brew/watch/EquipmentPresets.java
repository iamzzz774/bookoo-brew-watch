package coffee.bookoo.brew.watch;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

/** The phone is authoritative for preset lists. This document carries no commands or credentials. */
final class EquipmentPresets {
    static final String ROW_PREFIX="bookoo-native-equipment-v1-", KIND="bookoo-native-equipment", MT80="BOOKOO MT80";
    final List<String> drippers, grinders;
    final String lastDripper,lastGrinder;
    final boolean mt80Enabled;
    final String encoded;
    private EquipmentPresets(JSONObject obj) throws JSONException {
        if(obj.length()!=7 || !KIND.equals(obj.get("kind")) || !Integer.valueOf(1).equals(obj.get("schemaVersion"))) throw new JSONException("Unexpected preset schema");
        drippers=list(obj.getJSONArray("dripperPresets"),true);
        ArrayList<String> choices=new ArrayList<>(list(obj.getJSONArray("grinderPresets"),false));
        Object enabled=obj.get("mt80Enabled");
        if(!(enabled instanceof Boolean) || choices.contains(MT80)) throw new JSONException("Unexpected MT80 preset");
        mt80Enabled=(Boolean)enabled;
        if(mt80Enabled) choices.add(MT80);
        grinders=Collections.unmodifiableList(choices);
        lastDripper=selection(obj,"lastDripper",drippers);
        lastGrinder=selection(obj,"lastGrinder",grinders);
        encoded=obj.toString();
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
