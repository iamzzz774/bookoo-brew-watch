package coffee.bookoo.brew.watch;

import android.util.JsonReader;
import android.util.JsonToken;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/** MOTTO80 GATT v1 framing. appHello is the only exposed encoder. */
public final class Mt80Protocol {
    static final UUID SERVICE = UUID.fromString("4d543830-0001-4b80-8f00-424f4f4b4f4f");
    static final UUID RX = UUID.fromString("4d543830-0002-4b80-8f00-424f4f4b4f4f");
    static final UUID TX = UUID.fromString("4d543830-0003-4b80-8f00-424f4f4b4f4f");
    static final long MIN_RELEASE = 102190820L;
    private static final int HEADER = 8;
    private static final long FRAGMENT_TIMEOUT_MS = 2000;
    private static final Pattern NAME = Pattern.compile("BOOKOO\\s+MT80(?:\\s+[0-9a-f]{8})?", Pattern.CASE_INSENSITIVE);
    private static final Pattern INTEGER = Pattern.compile("-?(?:0|[1-9][0-9]*)");
    private byte[] payload;
    private int sequence, used;
    private long lastAt;

    static boolean matchesName(String name) {
        return name != null && NAME.matcher(name.trim()).matches();
    }

    static byte[][] appHello() {
        byte[] message = "{\"request\":{\"appHello\":{\"op\":\"handshake\"}}}".getBytes(StandardCharsets.UTF_8);
        byte[][] frames = new byte[(message.length + 11) / 12][];
        for (int i = 0; i < frames.length; i++) {
            int offset = 12 * i;
            int count = Math.min(12, message.length - offset);
            byte[] frame = new byte[HEADER + count];
            frame[0] = (byte) 0xa5;
            frame[1] = 1;
            putU16(frame, 4, message.length);
            putU16(frame, 6, offset);
            System.arraycopy(message, offset, frame, HEADER, count);
            frames[i] = frame;
        }
        return frames;
    }

    void reset() {
        payload = null;
        used = 0;
    }

    JSONObject add(byte[] frame, long elapsedMs) throws FormatException {
        if (payload != null && (elapsedMs < lastAt || elapsedMs - lastAt > FRAGMENT_TIMEOUT_MS)) reset();
        try {
            if (frame == null || frame.length <= HEADER || frame.length > 512
                    || frame[0] != (byte) 0xa5 || frame[1] != 1) throw new FormatException();
            int seq = u16(frame, 2), length = u16(frame, 4), offset = u16(frame, 6), count = frame.length - HEADER;
            if (length < 1 || length > 4096 || offset >= length || count > length - offset) throw new FormatException();
            if (offset == 0) {
                payload = new byte[length];
                sequence = seq;
                used = 0;
            } else if (payload == null || seq != sequence || length != payload.length || offset != used) {
                throw new FormatException();
            }
            System.arraycopy(frame, HEADER, payload, offset, count);
            used += count;
            lastAt = elapsedMs;
            if (used != length) return null;
            String content = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(payload)).toString();
            JSONObject document = decode(content);
            reset();
            return document;
        } catch (CharacterCodingException | FormatException e) {
            reset();
            throw new FormatException(e);
        }
    }

    // Android's JSONObject(String) accepts non-JSON syntax. Use the strict streaming reader for wire data.
    static JSONObject decode(String source) throws FormatException {
        try (JsonReader reader = new JsonReader(new StringReader(source))) {
            Object value = read(reader, 0);
            if (!(value instanceof JSONObject) || reader.peek() != JsonToken.END_DOCUMENT) throw new FormatException();
            return (JSONObject) value;
        } catch (IOException | JSONException | IllegalStateException e) {
            throw new FormatException(e);
        }
    }

    private static Object read(JsonReader r, int depth) throws IOException, JSONException, FormatException {
        if (depth > 32) throw new FormatException();
        switch (r.peek()) {
            case BEGIN_OBJECT:
                JSONObject object = new JSONObject();
                r.beginObject();
                while (r.hasNext()) {
                    String name = r.nextName();
                    if (object.has(name)) throw new FormatException();
                    object.put(name, read(r, depth + 1));
                }
                r.endObject();
                return object;
            case BEGIN_ARRAY:
                JSONArray array = new JSONArray();
                r.beginArray();
                while (r.hasNext()) array.put(read(r, depth + 1));
                r.endArray();
                return array;
            case STRING: return r.nextString();
            case BOOLEAN: return r.nextBoolean();
            case NULL: r.nextNull(); return JSONObject.NULL;
            case NUMBER:
                String literal = r.nextString();
                try {
                    if (INTEGER.matcher(literal).matches()) return Long.valueOf(literal);
                    double decimal = Double.parseDouble(literal);
                    return Double.isFinite(decimal) ? decimal : JSONObject.NULL;
                } catch (NumberFormatException ignored) {
                    // Out-of-range numbers cannot be any of the fields we consume.
                    return JSONObject.NULL;
                }
            default: throw new FormatException();
        }
    }

    static Long releaseVersion(JSONObject document) {
        JSONObject broadcast = document.optJSONObject("broadcast");
        JSONObject base = broadcast == null ? null : broadcast.optJSONObject("baseInfo");
        Object release = base == null ? null : base.opt("releaseVer");
        return integer(release) ? ((Number) release).longValue() : null;
    }

    static Sample sample(JSONObject document, long atMs, long elapsedMs) {
        JSONObject broadcast = document.optJSONObject("broadcast");
        JSONObject period = broadcast == null ? null : broadcast.optJSONObject("periodInfo");
        if (period == null || !validParameters(period, "bladeGap")) return null;
        Object state = period.opt("devState");
        if (!(state instanceof String) || ((String) state).isEmpty()) return null;
        return new Sample(atMs, elapsedMs, period.optInt("bladeGap"), period.optInt("feedingRpm"),
                period.optInt("grindRpm"), (String) state);
    }

    static boolean validParameters(JSONObject object, String gapName) {
        return object != null && inRange(object.opt(gapName), 0, 999)
                && inRange(object.opt("feedingRpm"), 10, 65) && inRange(object.opt("grindRpm"), 500, 1500);
    }

    static boolean integer(Object value) { return value instanceof Integer || value instanceof Long; }
    private static boolean inRange(Object value, int min, int max) {
        return integer(value) && ((Number) value).longValue() >= min && ((Number) value).longValue() <= max;
    }
    private static int u16(byte[] bytes, int i) { return (bytes[i] & 255) | ((bytes[i + 1] & 255) << 8); }
    private static void putU16(byte[] bytes, int i, int n) { bytes[i] = (byte) n; bytes[i + 1] = (byte) (n >> 8); }

    public static final class Sample {
        public final long atMs;
        public final int bladeGapUm, feedingRpm, grindRpm;
        public final String devState;
        final long elapsedMs;

        private Sample(long atMs, long elapsedMs, int bladeGapUm, int feedingRpm, int grindRpm, String devState) {
            this.atMs = atMs;
            this.elapsedMs = elapsedMs;
            this.bladeGapUm = bladeGapUm;
            this.feedingRpm = feedingRpm;
            this.grindRpm = grindRpm;
            this.devState = devState;
        }

        JSONObject parameters() throws JSONException {
            return new JSONObject().put("bladeGap", bladeGapUm).put("feedingRpm", feedingRpm).put("grindRpm", grindRpm);
        }
        boolean sameParameters(Sample other) {
            return other != null && bladeGapUm == other.bladeGapUm
                    && feedingRpm == other.feedingRpm && grindRpm == other.grindRpm;
        }
        boolean sameDisplay(Sample other) { return sameParameters(other) && Objects.equals(devState, other.devState); }
    }

    static final class FormatException extends Exception {
        private static final long serialVersionUID = 1L;
        FormatException() { super("Invalid MT80 message"); }
        FormatException(Exception cause) { super("Invalid MT80 message", cause); }
    }
}
