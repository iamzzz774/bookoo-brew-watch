package coffee.bookoo.brew.watch;

import android.util.JsonReader;
import android.util.JsonToken;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.HttpsURLConnection;

/** Synchronous, public-key-only Brew Guide Data API client. Call off the UI thread. */
public final class CloudClient {
    private static final Pattern USER_ID = Pattern.compile("[A-Za-z0-9._-]{1,128}");
    private static final Pattern PUBLISHABLE = Pattern.compile("sb_publishable_[A-Za-z0-9_-]+");
    private static final Pattern JWT_PART = Pattern.compile("[A-Za-z0-9_-]+");
    private static final Pattern NOTE_ID = Pattern.compile("bookoo-(0|[1-9][0-9]{0,38})");
    private static final Pattern GRAMS = Pattern.compile(
            "\\s*([+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?)\\s*(?:[gG]|克)?\\s*");
    private static final String BEANS = "coffee_beans";
    private static final String NOTES = "brewing_notes";
    private static final String BEAN_SELECT = "id,name:data->>name,roaster:data->>roaster,roastDate:data->>roastDate,remaining:data->>remaining,process:data->>process,componentProcess:data->blendComponents->0->>process";
    private static final String NOTE_SELECT = "id,user_id,deleted_at,watchCupId:data->bookoo->>watchCupId";
    private static final String[] BEAN_FIELDS = {"id", "name", "roaster", "roastDate", "remaining", "process", "componentProcess"};
    private static final Pattern ROAST_DATE = Pattern.compile("^(\\d{4})-(\\d{1,2})-(\\d{1,2})");
    private static final String[] NOTE_FIELDS = {"id", "user_id", "deleted_at", "watchCupId"};
    private static final int PAGE_SIZE = 80;
    private static final int MAX_PAGES = 64;
    private static final int MAX_BEAN_ROWS = 2000;
    private static final int MAX_BEAN_BYTES = 2 * 1024 * 1024;
    private static final int MAX_PAGE_BYTES = 256 * 1024;
    private static final int MAX_NOTE_READ_BYTES = 16 * 1024;
    private static final int MAX_POST_BYTES = 2 * 1024 * 1024;
    private static final int STOCK_BYTES=1024*1024;
    private static final Pattern STOCK_BEAN_ID=Pattern.compile("[A-Za-z0-9._-]{1,160}");
    private static final String STOCK_RECEIPT="bookooWatchStockReceiptV1";
    private static final long OPERATION_NANOS = TimeUnit.SECONDS.toNanos(45);

    public static final class Config {
        public final String url, key, userId, scope;
        private final boolean legacy;

        public Config(String url, String key, String userId) {
            this.url = normalizeOrigin(url);
            if (userId == null || !USER_ID.matcher(userId).matches()) {
                throw new IllegalArgumentException("Invalid cloud user ID");
            }
            if (key == null || key.length() > 4096) throw invalidKey();
            legacy = !PUBLISHABLE.matcher(key).matches();
            if (legacy && !legacyAnon(key)) throw invalidKey();
            this.key = key;
            this.userId = userId;
            scope = scopeHash(this.url, userId);
        }

        public boolean isLegacy() {
            return legacy;
        }

        private static IllegalArgumentException invalidKey() {
            return new IllegalArgumentException("A public cloud API key is required");
        }

        private static String normalizeOrigin(String value) {
            if (value != null && value.length() <= 2048) {
                try {
                    URI uri = new URI(value).parseServerAuthority();
                    String path = uri.getRawPath();
                    String host = uri.getHost();
                    String authority = uri.getRawAuthority();
                    int port = uri.getPort();
                    if ("https".equalsIgnoreCase(uri.getScheme()) && host != null
                            && host.indexOf('%') < 0 && authority != null && !authority.endsWith(":")
                            && uri.getRawUserInfo() == null && uri.getRawQuery() == null
                            && uri.getRawFragment() == null && ("".equals(path) || "/".equals(path))
                            && (port == -1 || (port > 0 && port <= 65535))) {
                        return "https://" + host.toLowerCase(Locale.ROOT)
                                + (port == -1 || port == 443 ? "" : ":" + port);
                    }
                } catch (URISyntaxException ignored) {
                    // Do not include the input or the URI parser's error in diagnostics.
                }
            }
            throw new IllegalArgumentException("A root HTTPS cloud URL is required");
        }

        private static boolean legacyAnon(String key) {
            String[] parts = key.split("\\.", -1);
            if (parts.length != 3) return false;
            try {
                for (String part : parts) if (!JWT_PART.matcher(part).matches()) return false;
                // This checks the public credential's type, not its signature or project affinity.
                // Only Supabase can authenticate the key.
                return decodeJwtPart(parts[2]).length == 32
                        && "HS256".equals(jwtClaim(parts[0], "alg"))
                        && "anon".equals(jwtClaim(parts[1], "role"));
            } catch (IOException | RuntimeException ignored) {
                return false;
            }
        }

        private static byte[] decodeJwtPart(String part) {
            byte[] decoded = Base64.getUrlDecoder().decode(part);
            if (!Base64.getUrlEncoder().withoutPadding().encodeToString(decoded).equals(part)) {
                throw invalidKey();
            }
            return decoded;
        }

        private static String jwtClaim(String part, String claim) throws IOException {
            try (JsonReader reader = new JsonReader(new StringReader(utf8(decodeJwtPart(part))))) {
                String value = null;
                reader.beginObject();
                while (reader.hasNext()) {
                    if (!claim.equals(reader.nextName())) {
                        reader.skipValue();
                    } else {
                        if (value != null || reader.peek() != JsonToken.STRING) throw invalidKey();
                        value = reader.nextString();
                    }
                }
                reader.endObject();
                if (reader.peek() != JsonToken.END_DOCUMENT) throw invalidKey();
                return value;
            }
        }

        private static String scopeHash(String origin, String userId) {
            try {
                byte[] digest = MessageDigest.getInstance("SHA-256")
                        .digest((origin + '\0' + userId).getBytes(StandardCharsets.UTF_8));
                StringBuilder hex = new StringBuilder(digest.length * 2);
                for (byte b : digest) {
                    hex.append(Character.forDigit((b & 0xff) >>> 4, 16));
                    hex.append(Character.forDigit(b & 0xf, 16));
                }
                return hex.toString();
            } catch (NoSuchAlgorithmException impossible) {
                throw new IllegalStateException("Cloud scope unavailable");
            }
        }
    }

    interface ConnectionFactory {
        HttpsURLConnection open(URL url) throws IOException;
    }

    private final Config config;
    private final ConnectionFactory connections;

    public CloudClient(Config config) {
        this(config, url -> (HttpsURLConnection) url.openConnection());
    }

    CloudClient(Config config, ConnectionFactory connections) {
        if (config == null || connections == null) throw new IllegalArgumentException("Missing cloud configuration");
        this.config = config;
        this.connections = connections;
    }

    public JSONArray listBeans() throws IOException {
        long deadline = System.nanoTime() + OPERATION_NANOS;
        List<Map<String,String>> beans = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int offset = 0, bytes = 0;
        for (int page = 0; page < MAX_PAGES; page++) {
            Reply reply = request(endpoint(BEANS, "select", BEAN_SELECT, "user_id", "eq." + config.userId,
                    "deleted_at", "is.null", "data->>beanType", "eq.filter", "order", "id.asc",
                    "limit", Integer.toString(PAGE_SIZE), "offset", Integer.toString(offset)),
                    null, Math.min(MAX_BEAN_BYTES - bytes, MAX_PAGE_BYTES), deadline);
            List<Map<String, String>> rows = readRows(reply, BEAN_FIELDS, PAGE_SIZE);
            if (rows.isEmpty()) {
                beans.sort((a,b)->{
                    long day=roastDate(a.get("roastDate"));
                    int date=Long.compare(day,roastDate(b.get("roastDate")));
                    if(date!=0) return date;
                    if(day!=Long.MAX_VALUE) {
                        int stock=Double.compare(positiveGrams(a.get("remaining")),positiveGrams(b.get("remaining")));
                        if(stock!=0) return stock;
                    }
                    return textOrEmpty(a.get("name")).compareTo(textOrEmpty(b.get("name")));
                });
                JSONArray ordered=new JSONArray();
                try {
                    for(Map<String,String> row : beans) ordered.put(new JSONObject().put("id",row.get("id"))
                        .put("name",textOrEmpty(row.get("name"))).put("roaster",textOrEmpty(row.get("roaster")))
                        .put("remaining",positiveGrams(row.get("remaining")))
                        .put("process",beanProcess(row.get("componentProcess"),row.get("process"))));
                } catch(JSONException invalid) { throw invalidReply(); }
                return ordered;
            }
            bytes += reply.body.length;
            offset += rows.size(); // Advance by actual size, not the requested limit.
            if (offset > MAX_BEAN_ROWS) throw new IOException("Cloud bean limit exceeded");
            int before = seen.size();
            for (Map<String, String> row : rows) {
                    String id = row.get("id");
                    if (id == null || id.trim().isEmpty() || id.length() > 512) throw invalidReply();
                    if (!seen.add(id)) continue;
                    double remaining = positiveGrams(row.get("remaining"));
                    if (remaining > 0) beans.add(row);
            }
            if (before == seen.size()) throw new IOException("Cloud bean pagination did not advance");
        }
        throw new IOException("Cloud bean page limit exceeded");
    }

    // Match the phone's prefix parser, including DateTime.tryParse's overflow normalization.
    static long roastDate(String value) {
        if(value==null) return Long.MAX_VALUE;
        java.util.regex.Matcher m=ROAST_DATE.matcher(value.trim().replace('/','-'));
        if(!m.find()) return Long.MAX_VALUE;
        return java.time.LocalDate.of(Integer.parseInt(m.group(1)),1,1)
                .plusMonths(Integer.parseInt(m.group(2))-1L).plusDays(Integer.parseInt(m.group(3))-1L).toEpochDay();
    }

    EquipmentPresets equipmentPresets() throws IOException {
        EquipmentPresets base=readEquipment(false);
        if(base==null) return null;
        EquipmentPresets preferences=readEquipment(true);
        return preferences!=null && base.sameEquipment(preferences)?preferences:base;
    }

    private EquipmentPresets readEquipment(boolean extended) throws IOException {
        String id=(extended?EquipmentPresets.PREFERENCES_PREFIX:EquipmentPresets.ROW_PREFIX)+config.scope;
        Reply reply=request(endpoint("user_settings","select","id,user_id,data","id","eq."+id,
            "user_id","eq."+config.userId,"limit","2"),null,131_072,System.nanoTime()+OPERATION_NANOS);
        if(reply.status!=200) throw httpFailure(reply.status);
        try {
            JSONArray rows=new JSONArray(utf8(reply.body));
            if(rows.length()==0) return null;
            JSONObject row=rows.getJSONObject(0);
            if(rows.length()!=1 || !id.equals(row.get("id")) || !config.userId.equals(row.get("user_id"))) throw invalidReply();
            EquipmentPresets found=EquipmentPresets.from(row.getJSONObject("data"));
            if(found.extended!=extended) throw invalidReply();
            return found;
        } catch(JSONException | RuntimeException invalid) { throw invalidReply(); }
    }

    /** Returns only after the exact nondeleted row and frozen cup identity have been read back. */
    public void upload(JSONObject note) throws IOException {
        byte[] body;
        String id, cupId;
        try {
            // Freeze the caller's note once, before any network action.
            String serialized = note == null ? null : note.toString();
            if (serialized == null || serialized.length() > MAX_POST_BYTES) throw invalidNote();
            JSONObject frozen = new JSONObject(serialized);
            Object idValue = frozen.opt("id");
            JSONObject bookoo = frozen.optJSONObject("bookoo");
            Object cupValue = bookoo == null ? null : bookoo.opt("watchCupId");
            if (!(idValue instanceof String) || !NOTE_ID.matcher((String) idValue).matches()
                    || !idValue.equals(cupValue)) throw invalidNote();
            id = (String) idValue;
            cupId = (String) cupValue;
            JSONObject row = new JSONObject().put("id", id).put("user_id", config.userId)
                    .put("data", frozen).put("updated_at", Instant.now().toString())
                    .put("deleted_at", JSONObject.NULL);
            body = row.toString().getBytes(StandardCharsets.UTF_8);
            if (body.length > MAX_POST_BYTES) throw invalidNote();
        } catch (JSONException | RuntimeException ignored) {
            throw invalidNote();
        }

        String lookup = endpoint(NOTES, "select", NOTE_SELECT, "id", "eq." + id,
                "user_id", "eq." + config.userId, "limit", "2");
        long deadline = System.nanoTime() + OPERATION_NANOS;
        if (verifyNote(lookup, id, cupId, deadline)) return;

        IOException uncertain = null;
        Reply post = null;
        try {
            post = request(endpoint(NOTES), body, 0, deadline);
        } catch (IOException e) {
            // A lost POST acknowledgement is not permission to POST again.
            uncertain = e;
        }
        if (post != null && post.status != 200 && post.status != 201 && post.status != 204) {
            if (post.status == 408 || post.status == 409 || post.status >= 500) uncertain = httpFailure(post.status);
            else throw httpFailure(post.status);
        }
        if (!verifyNote(lookup, id, cupId, deadline)) {
            if (uncertain != null) throw uncertain;
            throw new IOException("Cloud upload not confirmed");
        }
    }

    private boolean verifyNote(String lookup, String id, String cupId, long deadline) throws IOException {
        List<Map<String, String>> rows = readRows(request(lookup, null, MAX_NOTE_READ_BYTES, deadline), NOTE_FIELDS, 2);
        if (rows.isEmpty()) return false;
        Map<String, String> row = rows.get(0);
        if (rows.size() != 1 || !id.equals(row.get("id")) || !config.userId.equals(row.get("user_id"))
                || !cupId.equals(row.get("watchCupId")) || !row.containsKey("deleted_at")
                || row.get("deleted_at") != null) {
            throw new IOException("Cloud note identity conflict or deleted note");
        }
        return true;
    }

    static final class StockPlan {
        final String bean, cup, revision;
        final byte[] body;
        StockPlan(String bean,String cup,String revision,byte[] body) {
            this.bean=bean; this.cup=cup; this.revision=revision; this.body=body;
        }
        boolean alreadyApplied() { return body==null; }
    }

    private JSONObject stockRow(String bean,long deadline) throws IOException {
        if(bean==null || !STOCK_BEAN_ID.matcher(bean).matches()) throw new IOException("Invalid bean identity");
        Reply reply=request(endpoint(BEANS,"select","id,user_id,data,updated_at","id","eq."+bean,
            "user_id","eq."+config.userId,"deleted_at","is.null","limit","2"),null,STOCK_BYTES,deadline);
        if(reply.status!=200) throw httpFailure(reply.status);
        try {
            JSONArray rows=new JSONArray(utf8(reply.body));
            if(rows.length()==0) return null;
            JSONObject row=rows.getJSONObject(0);
            if(rows.length()!=1 || !bean.equals(row.get("id")) || !config.userId.equals(row.get("user_id"))
                || !"filter".equals(row.getJSONObject("data").get("beanType"))) throw invalidReply();
            String revision=row.getString("updated_at");
            if(revision.length()>48) throw invalidReply();
            java.time.OffsetDateTime.parse(revision);
            return row;
        } catch(JSONException | RuntimeException invalid) { throw invalidReply(); }
    }

    /** Uses the full fresh row, never the narrow offline list projection. */
    StockPlan prepareStock(String bean,String cup,java.math.BigDecimal dose) throws IOException {
        if(cup==null || !NOTE_ID.matcher(cup).matches() || dose==null || dose.signum()<=0
            || dose.compareTo(java.math.BigDecimal.valueOf(500))>0) throw new IOException("Invalid inventory request");
        JSONObject row=stockRow(bean,System.nanoTime()+OPERATION_NANOS);
        if(row==null) throw new MissingStock();
        try {
            JSONObject data=row.getJSONObject("data");
            if(receiptMatches(data,cup,dose)) return new StockPlan(bean,cup,null,null);
            String revision=row.getString("updated_at");
            Object remaining=data.get("remaining");
            if(!(remaining instanceof String || remaining instanceof Number)) throw invalidReply();
            String text=remaining.toString();
            Matcher grams=GRAMS.matcher(text);
            if(text.length()>64 || !grams.matches()) throw invalidReply();
            java.math.BigDecimal before=new java.math.BigDecimal(grams.group(1));
            if(before.signum()<0 || before.compareTo(java.math.BigDecimal.valueOf(1_000_000))>0
                || Math.abs((long)before.scale())>12) throw invalidReply();
            java.math.BigDecimal after=before.subtract(dose).max(java.math.BigDecimal.ZERO);
            data.put("remaining",after.stripTrailingZeros().toPlainString());
            data.put(STOCK_RECEIPT,new JSONObject().put("cup",cup).put("dose",dose.stripTrailingZeros().toPlainString()));
            Instant previous=java.time.OffsetDateTime.parse(revision).toInstant();
            Instant next=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
            if(!next.isAfter(previous)) next=previous.plusNanos(1000).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
            byte[] body=new JSONObject().put("data",data).put("updated_at",next.toString()).toString().getBytes(StandardCharsets.UTF_8);
            if(body.length>STOCK_BYTES) throw invalidReply();
            return new StockPlan(bean,cup,revision,body);
        } catch(JSONException | RuntimeException invalid) { throw invalidReply(); }
    }

    static final class MissingStock extends IOException { private static final long serialVersionUID=1L; }

    /** False means a successful request matched zero rows; every other failure is ambiguous. */
    boolean patchStock(StockPlan plan) throws IOException {
        if(plan==null || plan.alreadyApplied()) throw new IOException("No pending inventory update");
        Reply reply=request(endpoint(BEANS,"select","id","id","eq."+plan.bean,"user_id","eq."+config.userId,
            "deleted_at","is.null","updated_at","eq."+plan.revision),"PATCH",plan.body,
            "return=representation",MAX_NOTE_READ_BYTES,System.nanoTime()+OPERATION_NANOS);
        if(reply.status!=200) throw httpFailure(reply.status);
        List<Map<String,String>> rows=readRows(reply,new String[]{"id"},2);
        if(rows.isEmpty()) return false;
        if(rows.size()!=1 || !plan.bean.equals(rows.get(0).get("id"))) throw invalidReply();
        return true;
    }

    boolean hasStockReceipt(String bean,String cup,java.math.BigDecimal dose) throws IOException {
        JSONObject row=stockRow(bean,System.nanoTime()+OPERATION_NANOS);
        return row!=null && receiptMatches(row.optJSONObject("data"),cup,dose);
    }

    private static boolean receiptMatches(JSONObject data,String cup,java.math.BigDecimal dose) throws IOException {
        JSONObject receipt=data.optJSONObject(STOCK_RECEIPT);
        if(receipt==null || !cup.equals(receipt.opt("cup"))) return false;
        if(!dose.stripTrailingZeros().toPlainString().equals(receipt.opt("dose"))) throw invalidReply();
        return true;
    }

    private String endpoint(String table, String... parameters) throws IOException {
        StringBuilder address = new StringBuilder(config.url).append("/rest/v1/").append(table);
        for (int i = 0; i < parameters.length; i += 2) {
            address.append(i == 0 ? '?' : '&').append(URLEncoder.encode(parameters[i], "UTF-8"))
                    .append('=').append(URLEncoder.encode(parameters[i + 1], "UTF-8"));
        }
        return address.toString();
    }

    private Reply request(String address, byte[] post, int maxReadBytes, long deadline) throws IOException {
        return request(address,post==null?"GET":"POST",post,"resolution=ignore-duplicates,return=minimal",maxReadBytes,deadline);
    }

    private Reply request(String address,String method,byte[] payload,String prefer,int maxReadBytes,long deadline) throws IOException {
        HttpsURLConnection connection = null;
        try {
            int timeLeft = timeLeftMs(deadline);
            connection = connections.open(new URL(address));
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setConnectTimeout(Math.min(timeLeft, 8000));
            connection.setReadTimeout(Math.min(timeLeft, 12000));
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("Cache-Control", "no-cache, no-store");
            connection.setRequestProperty("apikey", config.key);
            if (config.isLegacy()) connection.setRequestProperty("Authorization", "Bearer " + config.key);
            connection.setRequestMethod(method);
            if (payload != null) {
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                connection.setRequestProperty("Prefer", prefer);
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(payload.length);
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(payload);
                }
            }
            int status = connection.getResponseCode();
            if (status < 100 || status > 599) throw new IOException();
            if (maxReadBytes==0 || (status != 200 && status != 206)) return new Reply(status, null);
            try (InputStream input = connection.getInputStream()) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    timeLeftMs(deadline);
                    if (count > maxReadBytes - bytes.size()) throw new IOException();
                    bytes.write(buffer, 0, count);
                }
                return new Reply(status, bytes.toByteArray());
            }
        } catch (IOException | RuntimeException ignored) {
            // URL/HTTP/TLS exceptions and server messages can contain credential-bearing text.
            throw new IOException("Cloud request failed or exceeded its limits");
        } finally {
            if (connection != null) {
                try { connection.disconnect(); }
                catch (RuntimeException ignored) { /* Do not expose transport internals during cleanup. */ }
            }
        }
    }

    private static int timeLeftMs(long deadline) throws IOException {
        long millis = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
        if (millis < 1) throw new IOException();
        return (int) millis;
    }

    private static final class Reply {
        final int status;
        final byte[] body;

        Reply(int status, byte[] body) {
            this.status = status;
            this.body = body;
        }
    }

    private static List<Map<String, String>> readRows(Reply reply, String[] fields, int rowLimit) throws IOException {
        if (reply.status != 200 && reply.status != 206) throw httpFailure(reply.status);
        try (JsonReader reader = new JsonReader(new StringReader(utf8(reply.body)))) {
            List<Map<String, String>> rows = new ArrayList<>();
            reader.beginArray();
            while (reader.hasNext()) {
                if (rows.size() == rowLimit) throw invalidReply();
                Map<String, String> row = new HashMap<>();
                reader.beginObject();
                while (reader.hasNext()) {
                    String name = reader.nextName();
                    boolean wanted = false;
                    for (String field : fields) if (field.equals(name)) wanted = true;
                    if (!wanted) {
                        reader.skipValue();
                        continue;
                    }
                    if (row.containsKey(name)) throw invalidReply();
                    JsonToken token = reader.peek();
                    if (token == JsonToken.NULL) {
                        reader.nextNull();
                        row.put(name, null);
                    } else if (token == JsonToken.STRING || (token == JsonToken.NUMBER && "remaining".equals(name))) {
                        String value = reader.nextString();
                        if (value.length() > 4096) throw invalidReply();
                        row.put(name, value);
                    } else throw invalidReply();
                }
                reader.endObject();
                rows.add(row);
            }
            reader.endArray();
            if (reader.peek() != JsonToken.END_DOCUMENT || (reply.status == 206 && rows.isEmpty())) throw invalidReply();
            return rows;
        } catch (IOException | RuntimeException ignored) {
            throw invalidReply();
        }
    }

    static String beanProcess(String component,String direct) {
        String trimmed=textOrEmpty(component).trim();
        return trimmed.isEmpty()?textOrEmpty(direct):trimmed;
    }

    static String utf8(byte[] bytes) throws CharacterCodingException {
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
    }

    private static double positiveGrams(String value) {
        if (value == null || value.length() > 128) return 0;
        Matcher match = GRAMS.matcher(value);
        if (!match.matches()) return 0;
        try {
            double grams = Double.parseDouble(match.group(1));
            return Double.isFinite(grams) && grams > 0 ? grams : 0;
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static String textOrEmpty(String text) { return text == null ? "" : text; }
    private static IOException invalidReply() { return new IOException("Invalid cloud response"); }
    private static IOException invalidNote() { return new IOException("Invalid watch note"); }
    private static IOException httpFailure(int status) { return new IOException("Cloud request failed (HTTP " + status + ")"); }
}
