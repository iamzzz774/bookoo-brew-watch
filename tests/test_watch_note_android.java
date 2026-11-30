package coffee.bookoo.brew.watch;

import android.app.Activity;
import android.app.Instrumentation;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.util.Base64;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Isolated Android fixture; no Activity, BLE, filesystem, network or queue access. */
final class WatchNoteAndroidTest {
    private static final int WEIGHT = 0xff4c9aff, FLOW = 0xfff5a623;
    private static final String PREFIX = "data:image/png;base64,";

    /** Invoke from an instrumentation worker or a host Android graphics runtime. */
    static void runChecks() throws Exception {
        JSONObject cup = new JSONObject().put("id", "bookoo-123456789012345678901")
                .put("scope", "synthetic-scope").put("startedAtMs", 1735689600123L)
                .put("elapsedMs", 12000).put("doseG", 10).put("tempC", 95).put("dripper", "V60")
                .put("bean", JSONObject.NULL).put("partial", false)
                .put("samples", new JSONArray("[[500,10,2],[2500,20,4],[8500,100,3],[10000,106,0.16],[11500,106.2,0.1]]"));
        String unchanged = cup.toString();
        JSONObject note = new JSONObject(WatchNote.build(cup).toString());
        require(unchanged.equals(cup.toString()), "Raw cup mutated");
        require(note.getString("id").equals(cup.getString("id")), "Wrong note identity");
        require(note.getJSONObject("params").getString("water").equals("106.2 g"), "Wrong end weight");
        Bitmap png = decode(note);
        try {
            // Prove both actual traces render on both sides with NO series-colored pixels in the gap.
            assertTraceAndGap(png, WEIGHT, 94, 271);
            assertTraceAndGap(png, FLOW, 330, 467);
        } finally {
            png.recycle();
        }

        JSONObject empty = new JSONObject(unchanged).put("partial", true).put("elapsedMs", 60001)
                .put("samples", new JSONArray());
        JSONObject partial = WatchNote.build(empty);
        require(partial.getJSONObject("bookoo").getBoolean("partial"), "Missing partial flag");
        require(!partial.getJSONObject("params").has("water"), "Invented partial weight");
        png = decode(partial);
        try {
            require(!contains(png, WEIGHT, 0, png.getWidth(), 94, 271), "Invented zero weight trace");
            require(!contains(png, FLOW, 0, png.getWidth(), 330, 467), "Invented zero flow trace");
        } finally {
            png.recycle();
        }
        try {
            WatchNote.build(empty.put("partial", false));
            throw new AssertionError("Invalid yield returned an upload candidate");
        } catch (JSONException expected) {
            require(expected.getMessage().contains("final brew weight"), "Unexpected encoding failure reason");
        }
    }

    private static Bitmap decode(JSONObject note) throws JSONException {
        String url = note.getString("image");
        JSONArray images = note.getJSONArray("images");
        require(images.length() == 1 && url.equals(images.getString(0)), "PNG fields disagree");
        require(url.startsWith(PREFIX) && !url.contains("\n"), "Not a single-line PNG data URL");
        byte[] bytes = Base64.decode(url.substring(PREFIX.length()), Base64.DEFAULT);
        byte[] magic = {(byte) 137, 80, 78, 71, 13, 10, 26, 10};
        require(bytes.length > magic.length, "PNG is empty");
        for (int i = 0; i < magic.length; i++) require(magic[i] == bytes[i], "Invalid PNG signature");
        Bitmap bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
        require(bitmap != null, "Cannot decode PNG");
        if (bitmap.getWidth() > 900 || bitmap.getHeight() > 520) {
            bitmap.recycle();
            throw new AssertionError("Unbounded note bitmap");
        }
        return bitmap;
    }

    private static void assertTraceAndGap(Bitmap bitmap, int color, int top, int bottom) {
        require(contains(bitmap, color, 130, 195, top, bottom), "Missing trace before gap");
        require(contains(bitmap, color, 640, 760, top, bottom), "Missing trace after gap");
        require(!contains(bitmap, color, 300, 600, top, bottom), "Series illegally connects across gap");
    }

    private static boolean contains(Bitmap bitmap, int color, int left, int right, int top, int bottom) {
        for (int y = top; y < bottom; y++) {
            for (int x = left; x < right; x++) {
                if (bitmap.getPixel(x, y) == color) return true;
            }
        }
        return false;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    /** Register coffee.bookoo.brew.watch.WatchNoteAndroidTest$Harness in a test-only manifest. */
    public static final class Harness extends Instrumentation {
        @Override public void onCreate(Bundle args) { super.onCreate(args); start(); }

        @Override public void onStart() {
            Bundle result = new Bundle();
            try {
                runChecks();
                result.putString("stream", "\nWatch note PNG, both curve gaps, and partial recording checks passed.\n");
                finish(Activity.RESULT_OK, result);
            } catch (Throwable failure) {
                result.putString("stream", "\nWatch note harness failed: " + failure + "\n");
                finish(Activity.RESULT_CANCELED, result);
            }
        }
    }
}
