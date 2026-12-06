package coffee.bookoo.brew.watch;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Converts a frozen local cup to a Brew Guide note; no queue, cloud or inventory side effects. */
final class WatchNote {
    private static final String EQUIPMENT = "BOOKOO Themis";
    private static final String METHOD = "手冲 / Pour-over";
    private static final Pattern ID = Pattern.compile("bookoo-[0-9]{1,39}");
    private static final long MAX_GAP_MS = 2500;
    private static final double FLOW_SPIKE = 20.0;
    private static final double END_FLOW_EPS = 0.2;
    private static final double END_DELTA_G = 1.0;
    private static final double MAX_YIELD_G = 3000.0; // Used by the downstream coffee-intake importer.
    private static final int WIDTH = 900, HEIGHT = 520;
    private static final float LEFT = 72, RIGHT = WIDTH - 36;
    private static final int INK = 0xff141414, MUTED = 0xff646464;
    private static final int WEIGHT = 0xff4c9aff, FLOW = 0xfff5a623;

    private WatchNote() {}

    /** A failure must leave the original cup queued. Partial notes require explicit upload policy. */
    static JSONObject build(JSONObject cup) throws JSONException {
        try {
            Prepared prepared = prepare(cup);
            JSONObject note=prepared.note;
            if (!cup.optBoolean("timerOnly")) {
                String image=render(prepared);
                note.put("image",image).put("images",new JSONArray().put(image));
            }
            // Android's JSONObject.toString() returns null on encoding failure.
            if (note.toString() == null) throw new JSONException("Cannot serialize watch note");
            return note;
        } catch (RuntimeException | OutOfMemoryError failure) {
            throw new JSONException("Cannot encode watch note image or JSON", failure);
        }
    }

    // Kept apart from Android graphics so the actual mapping and cleanup can run on a plain JVM.
    static final class Prepared {
        final JSONObject note;
        final List<Sample> samples;
        final long elapsedMs;
        final boolean partial;

        Prepared(JSONObject note, List<Sample> samples, long elapsedMs, boolean partial) {
            this.note = note;
            this.samples = samples;
            this.elapsedMs = elapsedMs;
            this.partial = partial;
        }
    }

    static final class Sample {
        final long ms;
        final double grams, flow;

        Sample(long ms, double grams, double flow) {
            this.ms = ms;
            this.grams = grams;
            this.flow = flow;
        }

        // Same baseline treatment as the phone, applied only to measured points for the plot.
        double plotValue(boolean flowPanel) { return Math.max(0.0, flowPanel ? flow : grams); }
    }

    static Prepared prepare(JSONObject cup) throws JSONException {
        if (cup == null) throw new JSONException("Missing watch cup");
        String id = text(cup.get("id"), "id");
        if (!ID.matcher(id).matches() || new BigInteger(id.substring(7)).bitLength() > 128) {
            throw new JSONException("Invalid watch cup id");
        }
        long startedAtMs = nonnegativeInteger(cup.get("startedAtMs"), "startedAtMs");
        if (startedAtMs == 0) throw new JSONException("Missing brew start time");
        long elapsedMs = nonnegativeInteger(cup.get("elapsedMs"), "elapsedMs");
        Object partialValue = cup.get("partial");
        if (!(partialValue instanceof Boolean)) throw new JSONException("Invalid partial flag");
        boolean partial = (Boolean) partialValue;
        boolean timerOnly=cup.optBoolean("timerOnly");
        if(timerOnly && (partial || cup.getJSONArray("samples").length()!=0)) throw new JSONException("Invalid timer cup");
        List<Sample> samples = clean(cup.getJSONArray("samples"), elapsedMs);

        Double yield = partial ? null : endYield(samples, elapsedMs);
        // A complete capture can still lack a stable final yield. Keep the measured curve, not an invented amount.
        // Phone stores epoch milliseconds, and separately stores duration as whole seconds.
        long totalTime = elapsedMs / 1000 + (elapsedMs % 1000 >= 500 ? 1 : 0);
        Double dose = optionalNumber(cup, "doseG");
        if (dose != null && dose < 0) throw new JSONException("Negative coffee dose");
        Double temp = optionalNumber(cup, "tempC");
        String dripper = optionalText(cup, "dripper");
        dripper = dripper == null ? "" : dripper.trim();

        JSONObject params = new JSONObject();
        if (dose != null && dose > 0) params.put("coffee", decimal(dose) + " g");
        String water = yield == null ? null : decimal(yield) + " g";
        String ratio = yield != null && dose != null && dose > 0 ? "1:" + decimal(round1(yield / dose)) : null;
        String temperature = temp == null ? null : decimal(temp) + "℃";
        if (water != null) params.put("water", water);
        if (ratio != null) params.put("ratio", ratio);
        if (temperature != null) params.put("temp", temperature);

        StringBuilder notes = new StringBuilder("BOOKOO 手冲");
        if(timerOnly) notes.append("（仅计时）");
        if (partial) notes.append("（手表记录不完整）");
        if (temperature != null || !dripper.isEmpty()) {
            notes.append('\n');
            if (temperature != null) notes.append("水温 ").append(temperature);
            if (!dripper.isEmpty()) {
                if (temperature != null) notes.append(" · ");
                notes.append("滤杯 ").append(dripper);
            }
        }
        // For partial cups, don't imply that a mean over the observed portion covers the brew.
        if (!partial) {
            double sum = 0;
            int count = 0;
            for (Sample sample : samples) {
                if (sample.flow > 0.05) { sum += sample.flow; count++; }
            }
            if (count != 0) notes.append("\n平均流速 ").append(decimal(round1(sum / count))).append(" g/s");
        }
        notes.append('\n');
        if(timerOnly) notes.append("用时 ");
        else notes.append(water == null ? "出液未确认" : "出液 " + water).append(" / ");
        notes.append(minutesSeconds(totalTime));
        if (ratio != null) notes.append(" / ").append(ratio);
        JSONObject grinder=cup.optJSONObject("grinderRecord");
        String grinderName=optionalText(cup,"grinderName");
        if(grinderName!=null && !grinderName.trim().isEmpty()) {
            params.put("grinder",grinderName);
            if(grinder==null) {
                notes.append("\n磨豆机 ").append(grinderName);
                if(cup.has("grindTicks")) {
                    long ticks=nonnegativeInteger(cup.get("grindTicks"),"grind setting");
                    if(ticks>9999) throw new JSONException("Invalid grind setting");
                    String setting=BigDecimal.valueOf(ticks,1).stripTrailingZeros().toPlainString();
                    params.put("grindSize",setting);
                    notes.append(" · 刻度 ").append(setting);
                }
            }
        }
        if (grinder!=null) {
            long gap=grinder.getLong("bladeGapUm"), feed=grinder.getLong("feedingRpm"), rpm=grinder.getLong("grindRpm");
            params.put("grindSize",gap+" μm").put("feedingRpm",feed+" rpm").put("grindRpm",rpm+" rpm");
            notes.append("\nMOTTO80 磨豆：研磨度 ").append(gap).append(" μm；下豆速度 ").append(feed)
                .append(" rpm；刀盘转速 ").append(rpm).append(" rpm");
        }

        JSONObject bookoo = new JSONObject().put("source", "bookoo-app")
                .put("scale", EQUIPMENT).put("schemaVersion", 1)
                .put("watchCupId", id).put("origin", "watch").put("partial", partial)
                .put("elapsedMs", elapsedMs);
        JSONObject note = new JSONObject().put("id", id).put("timestamp", startedAtMs)
                .put("updatedAt", startedAtMs).put("totalTime", totalTime)
                .put("equipment", EQUIPMENT).put("method", METHOD).put("bookoo", bookoo)
                .put("params", params).put("rating", 0).put("taste", new JSONObject())
                .put("notes", notes.toString());
        if(timerOnly) { bookoo.remove("scale"); bookoo.put("timerOnly",true); note.remove("equipment"); }
        if(grinder!=null) {
            note.put("grinderRecord",grinder);
            String status=grinder.has("snapshotId") || !grinder.has("eventId") ? "snapshot":"complete";
            note.put("mt80Request",new JSONObject().put("schemaVersion",1).put("collector","watch")
                .put("status",status).put("brewStartedAtMs",startedAtMs)
                .put("requestedAtMs",startedAtMs+elapsedMs));
        }
        if (!cup.isNull("bean")) {
            JSONObject bean = cup.getJSONObject("bean");
            Object beanId = bean.get("id");
            if (beanId instanceof Number) {
                beanId = nonnegativeInteger(beanId, "bean.id");
            } else if (text(beanId, "bean.id").trim().isEmpty()) {
                throw new JSONException("Missing bean identity");
            }
            String name = text(bean.get("name"), "bean.name");
            if (name.trim().isEmpty()) throw new JSONException("Missing bean identity");
            JSONObject info = new JSONObject().put("name", name);
            String roaster = optionalText(bean, "roaster");
            if (roaster != null) info.put("roaster", roaster);
            note.put("beanId", beanId).put("coffeeBeanInfo", info);
        }
        return new Prepared(note, samples, elapsedMs, partial);
    }

    private static List<Sample> clean(JSONArray rows, long elapsedMs) throws JSONException {
        List<Sample> stableFrames = new ArrayList<>();
        long lastMs = -1;
        for (int i = 0; i < rows.length(); i++) {
            JSONArray row = rows.getJSONArray(i);
            if (row.length() != 3) throw new JSONException("Invalid sample shape");
            long ms = nonnegativeInteger(row.get(0), "sample offset");
            if (ms < lastMs || ms > elapsedMs) throw new JSONException("Invalid sample order or duration");
            lastMs = ms;
            double grams = number(row.get(1), "sample weight");
            double flow = number(row.get(2), "sample flow");
            // Phone's impact detector. Do not create replacement data, especially at either end.
            if (Math.abs(flow) <= FLOW_SPIKE) stableFrames.add(new Sample(ms, grams, flow));
        }
        List<Sample> good = new ArrayList<>(stableFrames.size());
        for (int i = 0; i < stableFrames.size(); i++) {
            Sample now = stableFrames.get(i);
            if (i > 0 && i + 1 < stableFrames.size()) {
                Sample before = stableFrames.get(i - 1), after = stableFrames.get(i + 1);
                // Isolated weight-only excursion bracketed by nearby, near-identical readings.
                if (connect(before, after) && Math.abs(after.grams - before.grams) <= 3.0
                        && (now.grams > Math.max(before.grams, after.grams) + 10.0
                            || now.grams < Math.min(before.grams, after.grams) - 10.0)) continue;
            }
            good.add(now);
        }
        return good;
    }

    private static Double endYield(List<Sample> samples, long elapsedMs) throws JSONException {
        if (samples.size() < 2) return null;
        Sample last = samples.get(samples.size() - 1);
        if (elapsedMs - last.ms > MAX_GAP_MS || last.grams <= 0 || last.grams > MAX_YIELD_G
                || Math.abs(last.flow) > END_FLOW_EPS) return null;
        for (int i = samples.size() - 2; i >= 0; i--) {
            Sample prev = samples.get(i);
            if (!connect(prev, last) || prev.grams <= 0 || prev.grams > MAX_YIELD_G || Math.abs(prev.flow) > END_FLOW_EPS
                    || Math.abs(prev.grams - last.grams) > END_DELTA_G) return null;
            if (prev.ms != last.ms) {
                // Like the phone, report the final cleaned observation, not the peak or an invented value.
                double grams = round1(last.grams);
                return grams > 0 ? grams : null;
            }
        }
        return null;
    }

    static boolean connect(Sample from, Sample to) {
        return to.ms >= from.ms && to.ms - from.ms <= MAX_GAP_MS;
    }

    static String axisLabel(long seconds, long elapsedMs) {
        return elapsedMs <= 60_000 ? Long.toString(seconds) : minutesSeconds(seconds);
    }

    private static String minutesSeconds(long seconds) {
        long remainder = seconds % 60;
        return (seconds / 60) + ":" + (remainder < 10 ? "0" : "") + remainder;
    }

    private static double round1(double number) throws JSONException {
        if (!Double.isFinite(number)) throw new JSONException("Invalid brew summary number");
        return new BigDecimal(number).setScale(1, RoundingMode.HALF_UP).doubleValue();
    }

    private static String decimal(double value) {
        return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
    }

    private static long nonnegativeInteger(Object value, String field) throws JSONException {
        if (!(value instanceof Number)) throw new JSONException("Invalid " + field);
        try {
            long integer = value instanceof Integer || value instanceof Long ? ((Number) value).longValue()
                    : new BigDecimal(value.toString()).longValueExact();
            if (integer >= 0) return integer;
        } catch (NumberFormatException | ArithmeticException ex) {
            throw new JSONException("Invalid " + field, ex);
        }
        throw new JSONException("Invalid " + field);
    }

    private static double number(Object value, String field) throws JSONException {
        if (value instanceof Number) {
            double number = ((Number) value).doubleValue();
            if (Double.isFinite(number)) return number;
        }
        throw new JSONException("Invalid " + field);
    }

    private static Double optionalNumber(JSONObject object, String key) throws JSONException {
        return object.isNull(key) ? null : number(object.get(key), key);
    }

    private static String text(Object value, String field) throws JSONException {
        if (!(value instanceof String)) throw new JSONException("Invalid " + field);
        return (String) value;
    }

    private static String optionalText(JSONObject object, String key) throws JSONException {
        return object.isNull(key) ? null : text(object.get(key), key);
    }

    private static String render(Prepared prepared) throws JSONException {
        Bitmap bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(bitmap);
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            canvas.drawColor(0xffffffff);
            paint.setTypeface(Typeface.DEFAULT_BOLD);
            label(canvas, paint, "BOOKOO Pour-over" + (prepared.partial ? " · PARTIAL" : ""),
                    LEFT, 38, 25, INK, Paint.Align.LEFT);
            paint.setTypeface(Typeface.DEFAULT);
            if (prepared.samples.isEmpty()) {
                label(canvas, paint, "No usable samples", RIGHT, 38, 15, MUTED, Paint.Align.RIGHT);
            }
            panel(canvas, paint, prepared, false, 94, 270, WEIGHT);
            panel(canvas, paint, prepared, true, 330, 466, FLOW);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes) || bytes.size() == 0) {
                throw new JSONException("Cannot compress watch note PNG");
            }
            return "data:image/png;base64," + Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP);
        } finally {
            bitmap.recycle();
        }
    }

    private static void panel(Canvas canvas, Paint paint, Prepared p, boolean flowPanel,
                              float top, float bottom, int color) {
        label(canvas, paint, flowPanel ? "Flow (g/s)" : "Weight (g)", LEFT, top - 12,
                18, INK, Paint.Align.LEFT);
        double max = 0;
        for (Sample sample : p.samples) max = Math.max(max, sample.plotValue(flowPanel));
        // Positive finite range even for a flat trace. Leave headroom for the stroke.
        double hi = max == 0 ? 1.0 : (max <= Double.MAX_VALUE / 1.08 ? max * 1.08 : max);
        for (int i = 0; i <= 4; i++) {
            float y = bottom - (bottom - top) * i / 4;
            paint.setColor(0xffeeeeee);
            paint.setStrokeWidth(1);
            canvas.drawLine(LEFT, y, RIGHT, y, paint);
            double at = hi * (i / 4.0);
            String tick = at >= 100_000 ? String.format(java.util.Locale.ROOT, "%.1e", at)
                    : decimal(Math.round(at * 10) / 10.0);
            label(canvas, paint, tick, LEFT - 8, y + 5, 13, MUTED, Paint.Align.RIGHT);
        }

        long axisMs = Math.max(1000, p.elapsedMs);
        long seconds = axisMs / 1000;
        long step = seconds <= 8 ? 1 : seconds <= 16 ? 2 : seconds <= 40 ? 5
                : Math.max(10, (seconds / 80 + (seconds % 80 == 0 ? 0 : 1)) * 10);
        for (long sec = 0; sec <= seconds; sec += step) {
            float x = x(sec * 1000.0, axisMs);
            paint.setColor(0xfff4f4f4);
            canvas.drawLine(x, top, x, bottom, paint);
            label(canvas, paint, axisLabel(sec, p.elapsedMs), x, bottom + 18, 14, MUTED, Paint.Align.CENTER);
        }
        label(canvas, paint, p.elapsedMs <= 60_000 ? "Time (s)" : "Time (m:ss)", RIGHT,
                bottom + 37, 13, MUTED, Paint.Align.RIGHT);

        Path path = new Path();
        paint.setColor(color);
        canvas.save();
        canvas.clipRect(LEFT - 2, top, RIGHT + 2, bottom + 2);
        for (int i = 0; i < p.samples.size(); i++) {
            Sample sample = p.samples.get(i);
            float x = x(sample.ms, axisMs);
            float y = bottom - (float) (sample.plotValue(flowPanel) / hi) * (bottom - top);
            boolean from = i > 0 && connect(p.samples.get(i - 1), sample);
            if (from) {
                path.lineTo(x, y);
            } else {
                path.moveTo(x, y);
                if (i + 1 == p.samples.size() || !connect(sample, p.samples.get(i + 1))) {
                    canvas.drawCircle(x, y, 2.4f, paint);
                }
            }
        }
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(3);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        canvas.drawPath(path, paint);
        paint.setStyle(Paint.Style.FILL);
        canvas.restore();
    }

    private static float x(double offsetMs, long axisMs) {
        return LEFT + (float) (offsetMs / axisMs) * (RIGHT - LEFT);
    }

    private static void label(Canvas canvas, Paint paint, String value, float x, float baseline,
                              float size, int color, Paint.Align alignment) {
        paint.setColor(color);
        paint.setTextSize(size);
        paint.setTextAlign(alignment);
        canvas.drawText(value, x, baseline, paint);
    }
}
