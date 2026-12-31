package coffee.bookoo.brew.watch;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteDatabaseCorruptException;
import android.database.sqlite.SQLiteOpenHelper;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/** App-private bean snapshots, draft journal and acknowledged/unacknowledged cups. No transport. */
public final class BrewStore implements AutoCloseable {
    static final int MAX_BEANS = 1000, MAX_PENDING = 100, MAX_UPLOADED = 100;
    private static final long MAX_PENDING_BYTES = 2_000_000, MAX_UPLOADED_BYTES = 1_000_000;
    static final long INTERVAL_MS = 200, MAX_DURATION_MS = 15 * 60 * 1000L;
    static final int STOCK_NONE=WatchStock.NONE, STOCK_SENT=WatchStock.SENT,
        STOCK_CONFIRMED=WatchStock.CONFIRMED, STOCK_REVIEW=WatchStock.REVIEW;
    static final int MAX_SAMPLES = (int) (MAX_DURATION_MS / INTERVAL_MS) + 1;
    static final double MAX_NET_G = 20000, MAX_FLOW_GS = 1000;
    private static final int MAX_SCOPES = 16, MAX_BEAN_JSON = 1_000_000, MAX_CUP_JSON = 300_000;
    private static final int MAX_HEADER_JSON = 8000;
    private static final String DB_NAME = "brew-local-v1.db";
    private static final Pattern CUP_ID = Pattern.compile("bookoo-(0|[1-9][0-9]{0,38})");
    private static final String[] PAYLOAD = {"payload"};
    private static final String[] CUP_ROW = {"id", "payload", "uploaded", "length(CAST(payload AS BLOB))", "stock_state", "stock_revision"};
    private static final String[] POINT_ROW = {"ms", "net", "flow"};
    private final SQLiteOpenHelper helper;

    public BrewStore(Context context) {
        this(context, DB_NAME);
    }

    // Named store for isolated local tests.
    BrewStore(Context context, String name) {
        Context app = Objects.requireNonNull(context, "context").getApplicationContext();
        helper = new SQLiteOpenHelper(app == null ? context : app, name, null, 3, db -> {
            // SQLiteOpenHelper's default corruption handler may delete the database.
            throw new SQLiteDatabaseCorruptException("Local brew database is corrupt; it was not reset");
        }) {
            @Override public void onConfigure(SQLiteDatabase db) {
                db.execSQL("PRAGMA synchronous=FULL");
            }

            @Override public void onCreate(SQLiteDatabase db) {
                db.execSQL("CREATE TABLE beans (scope TEXT PRIMARY KEY NOT NULL, payload TEXT NOT NULL)");
                db.execSQL("CREATE TABLE cups (seq INTEGER PRIMARY KEY, id TEXT UNIQUE NOT NULL, "
                        + "payload TEXT NOT NULL, uploaded INTEGER NOT NULL CHECK(uploaded IN (0,1)), "
                        + "stock_state INTEGER NOT NULL DEFAULT 0 CHECK(stock_state BETWEEN 0 AND 3), stock_revision TEXT)");
                db.execSQL("CREATE TABLE draft (slot INTEGER PRIMARY KEY CHECK(slot=1), payload TEXT NOT NULL)");
                db.execSQL("CREATE TABLE draft_points (ms INTEGER PRIMARY KEY, net REAL NOT NULL, flow REAL NOT NULL)");
                createDeletedCups(db);
            }

            @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
                if((oldVersion!=1 && oldVersion!=2) || newVersion!=3)
                    throw new IllegalStateException("Unsupported local brew database version");
                if(oldVersion==1) {
                    db.execSQL("ALTER TABLE cups ADD COLUMN stock_state INTEGER NOT NULL DEFAULT 0 CHECK(stock_state BETWEEN 0 AND 3)");
                    db.execSQL("ALTER TABLE cups ADD COLUMN stock_revision TEXT");
                }
                createDeletedCups(db);
            }
        };
    }

    @Override public synchronized void close() { helper.close(); }

    public synchronized void replaceBeans(String scope, JSONArray beans) {
        String key = scope(scope);
        String payload = beanList(beans, false).toString();
        require(payload.length() <= MAX_BEAN_JSON, "Bean cache is too large");
        transaction(db -> {
            String previous = beanPayload(db, key);
            if (previous != null) readBeans(previous);  // A bad read is not an empty cache.
            else if (scalar(db, "SELECT count(*) FROM beans") >= MAX_SCOPES) {
                throw new IllegalStateException("Local bean cache has too many scopes");
            }
            ContentValues row = new ContentValues();
            row.put("scope", key);
            row.put("payload", payload);
            if (previous == null) db.insertOrThrow("beans", null, row);
            else if (db.update("beans", row, "scope=?", args(key)) != 1) throw damaged("bean cache", null);
            return null;
        });
    }

    public synchronized JSONArray beans(String scope) {
        String payload = beanPayload(helper.getReadableDatabase(), scope(scope));
        return payload == null ? new JSONArray() : readBeans(payload);
    }

    /** Accepts the finalized cup shape. Re-saving a retained ID/payload never revives an ACKed cup. */
    public synchronized void saveCup(JSONObject cup) {
        JSONObject checked = canonicalCup(cup);
        transaction(db -> {
            enqueue(db, checked);
            return null;
        });
    }

    /** Oldest-first; returned snapshots may be edited without changing the queue. */
    public synchronized JSONArray pending() {
        return cups(false);
    }
    static final String LOCAL_TIMER_SCOPE="local-timer";

    /** Newest-first, including pending and acknowledged cups; adds an uploaded boolean. */
    public synchronized JSONArray history() {
        return cups(true);
    }

    private static void createDeletedCups(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE deleted_cups (id TEXT PRIMARY KEY NOT NULL) WITHOUT ROWID");
    }

    private static boolean deleted(SQLiteDatabase db,String id) {
        try(Cursor c=db.query("deleted_cups",new String[]{"id"},"id=?",args(id),null,null,null)) {
            return c.moveToFirst();
        }
    }

    enum Removal { DELETED, MISSING, STOCK_PENDING, SYNC_BUSY }

    synchronized Removal deleteLocalCup(String id) {
        String key=cupId(id);
        return transaction(db->{
            CupRow row=findCup(db,key);
            if(row==null) return Removal.MISSING;
            if(row.stockState==STOCK_SENT) return Removal.STOCK_PENDING;
            ContentValues tombstone=new ContentValues(); tombstone.put("id",key);
            db.insertOrThrow("deleted_cups",null,tombstone);
            if(db.delete("cups","id=?",args(key))!=1) throw damaged("local cup deletion",null);
            return Removal.DELETED;
        });
    }

    synchronized boolean isPending(String id) {
        CupRow row=findCup(helper.getReadableDatabase(),cupId(id));
        return row!=null && !row.uploaded;
    }

    synchronized WatchStock.Attempt stockAttempt(String id) {
        CupRow row=findCup(helper.getReadableDatabase(),cupId(id));
        if(row==null) throw new IllegalStateException("Cup missing");
        return new WatchStock.Attempt(row.stockState,row.stockRevision);
    }

    /** Persist the original CAS revision before a request can reach the bean row. */
    synchronized void changeStockState(String id,int from,int to,String revision) {
        if(!((from==STOCK_NONE && to==STOCK_SENT) || ((from==STOCK_NONE || from==STOCK_SENT)
                && (to==STOCK_CONFIRMED || to==STOCK_REVIEW))) || (to==STOCK_SENT)!=(revision!=null))
            throw new IllegalArgumentException("Invalid inventory transition");
        if(revision!=null) validateRevision(revision);
        String key=cupId(id);
        transaction(db->{
            CupRow row=findCup(db,key);
            if(row==null || row.uploaded || row.stockState!=from || !stockEligible(row.cup))
                throw new IllegalStateException("Inventory intent changed");
            ContentValues v=new ContentValues(); v.put("stock_state",to); v.put("stock_revision",revision);
            if(db.update("cups",v,"id=?",args(key))!=1) throw damaged("inventory intent",null);
            return null;
        });
    }

    private static void validateRevision(String revision) {
        require(revision.length()<=48,"Invalid inventory revision");
        try { java.time.OffsetDateTime.parse(revision); }
        catch(java.time.DateTimeException malformed) { throw new IllegalArgumentException("Invalid inventory revision"); }
    }

    static boolean stockEligible(JSONObject cup) {
        return cup.optJSONObject("bean")!=null && cup.optBoolean("deductStock",false)
            && !cup.optBoolean("partial",true);
    }

    /** Called only after a successful external ACK. Repeated/late ACKs are harmless. */
    public synchronized void markUploaded(String id) {
        String key = cupId(id);
        transaction(db -> {
            CupRow existing = findCup(db, key);
            if (existing == null || existing.uploaded) return null;
            if(stockEligible(existing.cup) && existing.stockState!=STOCK_CONFIRMED && existing.stockState!=STOCK_REVIEW)
                throw new IllegalStateException("Inventory still pending");
            ContentValues values = new ContentValues();
            values.put("uploaded", 1);
            if (db.update("cups", values, "id=?", args(key)) != 1) throw damaged("cup queue", null);
            pruneUploaded(db);
            return null;
        });
    }

    private JSONArray cups(boolean includeUploaded) {
        JSONArray result = new JSONArray();
        int pending = 0, uploaded = 0;
        long pendingBytes = 0, uploadedBytes = 0;
        try (Cursor cursor = helper.getReadableDatabase().query("cups", CUP_ROW,
                includeUploaded ? null : "uploaded=0", null, null, null,
                includeUploaded ? "seq DESC" : "seq ASC")) {
            while (cursor.moveToNext()) {
                CupRow row = cupRow(cursor);
                boolean exceedsLimit = row.uploaded
                        ? ++uploaded > MAX_UPLOADED || (uploadedBytes += row.bytes) > MAX_UPLOADED_BYTES
                        : ++pending > MAX_PENDING || (pendingBytes += row.bytes) > MAX_PENDING_BYTES;
                if (exceedsLimit) {
                    throw damaged("cup queue bounds", null);
                }
                if (includeUploaded) {
                    put(row.cup, "uploaded", row.uploaded);
                    if(stockEligible(row.cup)) put(row.cup,"stockState",row.stockState);
                }
                if(includeUploaded || !LOCAL_TIMER_SCOPE.equals(row.cup.optString("scope"))) result.put(row.cup);
            }
        }
        return result;
    }

    private static void enqueue(SQLiteDatabase db, JSONObject cup) {
        String id = (String) field(cup, "id");
        String payload = cup.toString();
        require(payload.length() <= MAX_CUP_JSON, "Cup is too large");
        if (deleted(db,id)) throw new IllegalArgumentException("Cup was removed locally");
        CupRow present = findCup(db, id);
        if (present != null) {
            if (!present.cup.toString().equals(payload)) throw new IllegalArgumentException("Cup ID already in use");
            return;
        }
        if (scalar(db, "SELECT count(*) FROM cups WHERE uploaded=0") >= MAX_PENDING
                || scalar(db, "SELECT coalesce(sum(length(CAST(payload AS BLOB))),0) FROM cups WHERE uploaded=0")
                > MAX_PENDING_BYTES - payload.getBytes(StandardCharsets.UTF_8).length) {
            throw new IllegalStateException("Local cup queue is full; pending cups were kept");
        }
        ContentValues values = new ContentValues();
        values.put("id", id);
        values.put("payload", payload);
        values.put("uploaded", 0);
        db.insertOrThrow("cups", null, values);
    }

    private static void pruneUploaded(SQLiteDatabase db) {
        long excessCount = scalar(db, "SELECT count(*) FROM cups WHERE uploaded=1") - MAX_UPLOADED;
        long excessBytes = scalar(db, "SELECT coalesce(sum(length(CAST(payload AS BLOB))),0) FROM cups WHERE uploaded=1")
                - MAX_UPLOADED_BYTES;
        if (excessCount <= 0 && excessBytes <= 0) return;
        List<String> prune = new ArrayList<>();
        try (Cursor cursor = db.query("cups", CUP_ROW, "uploaded=1", null, null, null, "seq ASC")) {
            while (excessCount > 0 || excessBytes > 0) {
                if (!cursor.moveToNext()) throw damaged("cup queue", null);
                CupRow row = cupRow(cursor);
                prune.add(row.id);
                excessCount--;
                excessBytes -= row.bytes;
            }
        }
        for (String old : prune) {
            if (db.delete("cups", "id=? AND uploaded=1", args(old)) != 1) throw damaged("cup queue", null);
        }
    }

    synchronized void beginDraft(JSONObject header) {
        String payload = canonicalHeader(header, 7).toString();
        transaction(db -> {
            if (draftHeader(db) != null) throw new IllegalStateException("Resolve the interrupted brew first");
            if (findCup(db, (String) field(header, "id")) != null) throw new IllegalStateException("Cup ID already in use");
            ContentValues values = new ContentValues();
            values.put("slot", 1);
            values.put("payload", payload);
            db.insertOrThrow("draft", null, values);
            return null;
        });
    }

    synchronized boolean hasDraft() {
        // A cheap presence check for UI transitions. Recovery validates the full draft.
        try (Cursor cursor = helper.getReadableDatabase().rawQuery(
                "SELECT (SELECT count(*) FROM draft), EXISTS(SELECT 1 FROM draft_points)", null)) {
            if (!cursor.moveToFirst()) throw damaged("draft", null);
            long rows = cursor.getLong(0);
            if (rows == 1) return true;
            if (rows != 0 || cursor.getInt(1) != 0) throw damaged("draft", null);
            return false;
        }
    }

    synchronized Draft readDraft() {
        return transaction(BrewStore::loadDraft);
    }

    /** Append only the new samples; no rewrite of the older curve on each checkpoint. */
    synchronized void appendDraft(String id, List<Point> points, int from) {
        if (from == points.size()) return;
        transaction(db -> {
            checkDraft(draftHeader(db), id);
            try (Cursor cursor = db.query("draft_points", new String[]{"ms"}, null, null, null, null,
                    "ms DESC", "1")) {
                if (cursor.moveToFirst() != (from > 0)
                        || (from > 0 && cursor.getLong(0) != points.get(from - 1).ms)) {
                    throw damaged("draft checkpoint", null);
                }
            }
            for (int i = from; i < points.size(); i++) {
                Point point = points.get(i);
                ContentValues values = new ContentValues();
                values.put("ms", point.ms);
                values.put("net", point.net);
                values.put("flow", point.flow);
                db.insertOrThrow("draft_points", null, values);
            }
            return null;
        });
    }

    synchronized void sealDraft(JSONObject cup) {
        JSONObject checked = canonicalCup(cup);
        transaction(db -> {
            Draft onDisk = loadDraft(db);
            String id = (String) field(checked, "id");
            checkDraft(onDisk == null ? null : onDisk.header, id);
            if (!onDisk.header.toString().equals(canonicalHeader(checked, 10).toString())
                    || !samples(onDisk.points).toString().equals(field(checked, "samples").toString())) {
                throw damaged("draft does not match the cup", null);
            }
            enqueue(db, checked);
            clearDraft(db);
            return null;
        });
    }

    synchronized void discardDraft(String expectedId) {
        transaction(db -> {
            Draft draft = loadDraft(db);
            if (expectedId != null) checkDraft(draft == null ? null : draft.header, expectedId);
            if (draft != null) clearDraft(db);
            return null;
        });
    }

    private static void clearDraft(SQLiteDatabase db) {
        db.delete("draft_points", null, null);
        if (db.delete("draft", "slot=1", null) != 1) throw damaged("draft", null);
    }

    private static Draft loadDraft(SQLiteDatabase db) {
        JSONObject header = draftHeader(db);
        if (header == null) return null;
        ArrayList<Point> points = new ArrayList<>();
        try (Cursor cursor = db.query("draft_points", POINT_ROW, null, null, null, null, "ms ASC")) {
            long previous = -INTERVAL_MS;
            while (cursor.moveToNext()) {
                if (points.size() == MAX_SAMPLES || cursor.getType(0) != Cursor.FIELD_TYPE_INTEGER
                        || !numeric(cursor.getType(1)) || !numeric(cursor.getType(2))) throw damaged("draft points", null);
                try {
                    Point point = point(cursor.getLong(0), cursor.getDouble(1), cursor.getDouble(2), previous, MAX_DURATION_MS);
                    points.add(point);
                    previous = point.ms;
                } catch (IllegalArgumentException e) {
                    throw damaged("draft points", e);
                }
            }
        }
        return new Draft(header, points);
    }

    private static boolean numeric(int cursorType) {
        return cursorType == Cursor.FIELD_TYPE_FLOAT || cursorType == Cursor.FIELD_TYPE_INTEGER;
    }

    private static JSONObject draftHeader(SQLiteDatabase db) {
        try (Cursor cursor = db.query("draft", new String[]{"slot", "payload"}, null, null, null, null, null)) {
            if (cursor.moveToFirst()) {
                if (cursor.getLong(0) != 1 || cursor.getType(1) != Cursor.FIELD_TYPE_STRING) throw damaged("draft", null);
                try {
                    JSONObject header = canonicalHeader(parseObject(cursor.getString(1), MAX_HEADER_JSON), 7);
                    if (cursor.moveToNext()) throw damaged("draft", null);
                    return header;
                } catch (IllegalArgumentException e) {
                    throw damaged("draft", e);
                }
            }
        }
        try (Cursor cursor = db.rawQuery("SELECT 1 FROM draft_points LIMIT 1", null)) {
            if (cursor.moveToFirst()) throw damaged("orphaned draft points", null);
        }
        return null;
    }

    private static void checkDraft(JSONObject header, String id) {
        if (header == null || !id.equals(field(header, "id"))) throw damaged("draft changed", null);
    }

    private static String beanPayload(SQLiteDatabase db, String scope) {
        try (Cursor cursor = db.query("beans", PAYLOAD, "scope=?", args(scope), null, null, null)) {
            if (!cursor.moveToFirst()) return null;
            if (cursor.getType(0) != Cursor.FIELD_TYPE_STRING) throw damaged("bean cache", null);
            return cursor.getString(0);
        }
    }

    private static JSONArray readBeans(String payload) {
        try {
            return beanList(array(parse(payload, MAX_BEAN_JSON)), true);
        } catch (IllegalArgumentException e) {
            throw damaged("bean cache", e);
        }
    }

    private static CupRow findCup(SQLiteDatabase db, String id) {
        try (Cursor cursor = db.query("cups", CUP_ROW, "id=?", args(id), null, null, null)) {
            return cursor.moveToFirst() ? cupRow(cursor) : null;
        }
    }

    private static CupRow cupRow(Cursor cursor) {
        try {
            require(cursor.getType(0) == Cursor.FIELD_TYPE_STRING && cursor.getType(1) == Cursor.FIELD_TYPE_STRING
                    && cursor.getType(2) == Cursor.FIELD_TYPE_INTEGER, "Bad cup row types");
            String id = cursor.getString(0);
            String payload = cursor.getString(1);
            JSONObject cup = canonicalCup(parseObject(payload, MAX_CUP_JSON));
            long uploaded = cursor.getLong(2);
            require(id.equals(field(cup, "id")) && (uploaded == 0 || uploaded == 1), "Cup row does not match payload");
            require(cursor.getType(3)==Cursor.FIELD_TYPE_INTEGER && cursor.getType(4)==Cursor.FIELD_TYPE_INTEGER
                    && (cursor.isNull(5) || cursor.getType(5)==Cursor.FIELD_TYPE_STRING), "Invalid inventory row types");
            long bytes=cursor.getLong(3), stock=cursor.getLong(4);
            String revision=cursor.getString(5);
            require(bytes>0 && stock>=STOCK_NONE && stock<=STOCK_REVIEW
                && (stock==STOCK_SENT)==(revision!=null) && (stock==STOCK_NONE || stockEligible(cup))
                && (uploaded==0 || !stockEligible(cup) || stock>=STOCK_CONFIRMED), "Invalid inventory row");
            if(revision!=null) validateRevision(revision);
            return new CupRow(id, cup, uploaded == 1, bytes, (int)stock,revision);
        } catch (IllegalArgumentException e) {
            throw damaged("cup queue", e);
        }
    }

    private interface Operation<T> { T run(SQLiteDatabase db); }

    private <T> T transaction(Operation<T> operation) {
        SQLiteDatabase db = helper.getWritableDatabase();
        db.beginTransaction();
        try {
            T result = operation.run(db);
            db.setTransactionSuccessful();
            return result;
        } finally {
            db.endTransaction();
        }
    }

    private static long scalar(SQLiteDatabase db, String sql) {
        try (Cursor cursor = db.rawQuery(sql, null)) {
            if (!cursor.moveToFirst()) throw damaged("row count", null);
            long count = cursor.getLong(0);
            if (cursor.getType(0) != Cursor.FIELD_TYPE_INTEGER || count < 0) throw damaged("row count", null);
            return count;
        }
    }

    private static String[] args(String value) { return new String[]{value}; }

    static final class Point {
        final long ms;
        final double net, flow;
        Point(long ms, double net, double flow) {
            this.ms = ms;
            this.net = net == 0 ? 0 : net;
            this.flow = flow == 0 ? 0 : flow;
        }
    }

    static final class Draft {
        final JSONObject header;
        final ArrayList<Point> points;
        Draft(JSONObject header, ArrayList<Point> points) {
            this.header = header;
            this.points = points;
        }
    }

    private static final class CupRow {
        final String id;
        final JSONObject cup;
        final boolean uploaded;
        final long bytes;
        final int stockState;
        final String stockRevision;
        CupRow(String id, JSONObject cup, boolean uploaded, long bytes,int stockState,String stockRevision) {
            this.id = id;
            this.cup = cup;
            this.uploaded = uploaded;
            this.bytes = bytes;
            this.stockState=stockState;
            this.stockRevision=stockRevision;
        }
    }

    static final int MAX_GRIND_TICKS=9999;

    static JSONObject header(String id, String scope, long startedAtMs, double doseG, int tempC,
                             String dripper, JSONObject bean) {
        return header(id,scope,startedAtMs,doseG,tempC,dripper,bean,null,null);
    }

    static JSONObject header(String id, String scope, long startedAtMs, double doseG, int tempC,
                             String dripper, JSONObject bean, String grinderName,Integer grindTicks) {
        JSONObject result = new JSONObject();
        put(result, "id", cupId(id));
        put(result, "scope", scope(scope));
        require(startedAtMs > 0, "Invalid brew start time");
        put(result, "startedAtMs", startedAtMs);
        put(result, "doseG", number(doseG, 0.1, 500, "brew dose"));
        require(tempC >= 0 && tempC <= 110, "Invalid brew temperature");
        put(result, "tempC", tempC);
        put(result, "dripper", text(dripper, 128, false, "dripper"));
        put(result, "bean", bean==null?JSONObject.NULL:canonicalBean(bean, false));
        if(grinderName!=null) put(result,"grinderName",text(grinderName,80,false,"grinder name"));
        if(grindTicks!=null) {
            require(grinderName!=null && !Mt80Selection.MODEL.equals(grinderName) && !"BOOKOO MT80".equals(grinderName),"Manual setting needs a manual grinder");
            put(result,"grindTicks",checkedGrind(grindTicks));
        }
        return result;
    }

    static JSONObject finalized(JSONObject header, List<Point> points, long elapsed, boolean partial) {
        JSONObject result = canonicalHeader(header, 7);
        put(result, "elapsedMs", elapsed);
        put(result, "samples", samples(points));
        put(result, "partial", partial);
        return result;
    }

    private static JSONObject canonicalHeader(JSONObject json, int fields) {
        require(json != null && json.length() == fields+(fields==10 && json.has("grinderRecord")?1:0)
            +(json.has("grinderName")?1:0)+(json.has("grindTicks")?1:0)
            +(json.has("deductStock")?1:0)+(json.has("timerOnly")?1:0), "Unexpected brew fields");
        Object rawBean=field(json,"bean");
        JSONObject bean=rawBean==JSONObject.NULL?null:canonicalBean(object(rawBean),true);
        JSONObject result=header(cupId(field(json, "id")), scope(field(json, "scope")),
                integer(field(json, "startedAtMs"), "brew start time"),
                number(field(json, "doseG"), 0.1, 500, "brew dose"),
                (int) number(integer(field(json, "tempC"), "brew temperature"), 0, 110, "brew temperature"),
                text(field(json, "dripper"), 128, false, "dripper"),
                bean,
                json.has("grinderName")?text(field(json,"grinderName"),80,false,"grinder name"):null,
                json.has("grindTicks")?checkedGrind(field(json,"grindTicks")):null);
        if(json.has("timerOnly")) {
            require(Boolean.TRUE.equals(field(json,"timerOnly")),"Invalid timer mode");
            put(result,"timerOnly",true);
        }
        if(LOCAL_TIMER_SCOPE.equals(result.optString("scope")))
            require(result.optBoolean("timerOnly") && bean==null && !json.has("deductStock"),"Invalid local timer");
        if(json.has("deductStock")) {
            require(bean!=null && Boolean.TRUE.equals(field(json,"deductStock")),"Invalid inventory option");
            put(result,"deductStock",true);
        }
        return result;
    }

    private static int checkedGrind(Object raw) {
        long ticks=integer(raw,"grind setting");
        require(ticks>=0 && ticks<=MAX_GRIND_TICKS,"Invalid grind setting");
        return (int)ticks;
    }

    private static JSONObject canonicalCup(JSONObject json) {
        JSONObject result = canonicalHeader(json, 10);
        long elapsed = integer(field(json, "elapsedMs"), "brew elapsed time");
        require(elapsed >= 0 && elapsed <= MAX_DURATION_MS, "Invalid brew elapsed time");
        Object partial = field(json, "partial");
        require(partial instanceof Boolean, "Invalid partial flag");
        JSONArray data = array(field(json, "samples"));
        boolean timerOnly=result.optBoolean("timerOnly");
        require(timerOnly ? data.length()==0 && !(Boolean)partial : data.length()>=2 && data.length()<=MAX_SAMPLES,
                "Invalid cup sample count");
        JSONArray clean = new JSONArray();
        long previous = -INTERVAL_MS;
        for (int i = 0; i < data.length(); i++) {
            JSONArray row = array(data.opt(i));
            require(row.length() == 3, "Invalid sample shape");
            Point point = point(integer(row.opt(0), "sample time"), number(row.opt(1), -MAX_NET_G, MAX_NET_G, "net grams"),
                    number(row.opt(2), -MAX_FLOW_GS, MAX_FLOW_GS, "flow"), previous, elapsed);
            clean.put(sample(point));
            previous = point.ms;
        }
        require(timerOnly || ((Boolean) partial ? elapsed == previous : elapsed - previous <= Telemetry.STALE_MS),
                "Invalid cup sample ending");
        put(result, "elapsedMs", elapsed);
        put(result, "samples", clean);
        put(result, "partial", partial);
        if(json.has("grinderRecord")) {
            require(!json.has("grindTicks"),"Cannot combine manual grind and MT80 telemetry");
            JSONObject record=object(field(json,"grinderRecord"));
            require(record.toString().length()<=32_000 && record.optInt("schemaVersion")==1
                && Mt80Selection.MODEL.equals(record.optString("model"))
                && (Mt80Selection.EVENT_SOURCE.equals(record.optString("source"))
                    || Mt80Selection.SNAPSHOT_SOURCE.equals(record.optString("source"))),"Invalid grinder record");
            for(String key:new String[]{"bladeGapUm","feedingRpm","grindRpm"})
                require(integer(field(record,key),"grinder parameter")>=0,"Invalid grinder parameter");
            put(result,"grinderRecord",parseObject(record.toString(),32_000));
        }
        return result;
    }

    private static Point point(long ms, double net, double flow, long previous, long elapsed) {
        require(ms >= 0 && ms <= elapsed && ms - previous >= INTERVAL_MS, "Invalid sample time/order");
        return new Point(ms, number(net, -MAX_NET_G, MAX_NET_G, "net grams"),
                number(flow, -MAX_FLOW_GS, MAX_FLOW_GS, "flow"));
    }

    private static JSONArray samples(List<Point> points) {
        JSONArray data = new JSONArray();
        for (Point point : points) data.put(sample(point));
        return data;
    }

    private static JSONArray sample(Point p) {
        // Using Number wrappers keeps the same representation after a SQLite/JSON round trip.
        return new JSONArray().put(p.ms).put((Object) p.net).put((Object) p.flow);
    }

    private static JSONArray beanList(JSONArray beans, boolean strict) {
        require(beans != null && beans.length() <= MAX_BEANS, "Invalid bean count");
        JSONArray clean = new JSONArray();
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < beans.length(); i++) {
            JSONObject bean = canonicalBean(object(beans.opt(i)), strict);
            require(ids.add(field(bean, "id").toString()), "Duplicate bean ID");
            clean.put(bean);
        }
        return clean;
    }

    private static JSONObject canonicalBean(JSONObject bean, boolean strict) {
        require(bean != null && (!strict || (bean.length() == (bean.has("process") ? 5 : 4) && bean.has("roaster") && bean.has("remaining"))),
                "Invalid bean fields");
        Object id = field(bean, "id");
        Object remaining = bean.opt("remaining"), roaster = bean.opt("roaster");
        JSONObject clean = new JSONObject();
        if (id instanceof Number) {
            long numericId = integer(id, "bean ID");
            require(numericId >= 0, "Invalid bean ID");
            put(clean, "id", numericId);
        } else {
            put(clean, "id", text(id, 128, false, "bean ID"));
        }
        put(clean, "name", text(field(bean, "name"), 256, false, "bean name"));
        put(clean, "roaster", roaster == null || roaster == JSONObject.NULL ? "" : text(roaster, 128, true, "roaster"));
        put(clean, "remaining", remaining == null || remaining == JSONObject.NULL ? JSONObject.NULL
                : number(remaining, 0, 1_000_000, "bean remaining"));
        Object process=bean.opt("process");
        if(process instanceof String && EquipmentPresets.validProcess((String)process)) put(clean,"process",process);
        return clean;
    }

    private static String scope(Object value) { return text(value, 160, false, "bean scope"); }

    private static String cupId(Object value) {
        require(value instanceof String, "Invalid cup ID");
        String id = (String) value;
        require(id.length() <= 46 && CUP_ID.matcher(id).matches()
                && new BigInteger(id.substring(7)).bitLength() <= 128, "Invalid cup ID");
        return id;
    }

    private static String text(Object value, int max, boolean empty, String label) {
        require(value instanceof String, "Invalid " + label);
        String s = (String) value;
        require(s.length() <= max && (empty || !s.trim().isEmpty()), "Invalid " + label);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            require(!Character.isISOControl(c), "Invalid " + label);
            if (Character.isHighSurrogate(c)) {
                require(i + 1 < s.length() && Character.isLowSurrogate(s.charAt(++i)), "Invalid " + label);
            } else require(!Character.isLowSurrogate(c), "Invalid " + label);
        }
        return s;
    }

    private static long integer(Object value, String label) {
        require(value instanceof Number, "Invalid " + label);
        if (value instanceof Long || value instanceof Integer || value instanceof Short || value instanceof Byte) {
            return ((Number) value).longValue();
        }
        try {
            return new BigDecimal(value.toString()).longValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
            throw new IllegalArgumentException("Invalid " + label, e);
        }
    }

    private static double number(Object value, double min, double max, String label) {
        require(value instanceof Number, "Invalid " + label);
        double number = ((Number) value).doubleValue();
        require(Double.isFinite(number) && number >= min && number <= max, "Invalid " + label);
        return number;
    }

    private static Object field(JSONObject json, String key) {
        Object value = json.opt(key);
        require(value != null, "Missing brew field: " + key);
        return value;
    }

    private static JSONObject object(Object value) {
        require(value instanceof JSONObject, "Expected object in brew payload");
        return (JSONObject) value;
    }

    private static JSONArray array(Object value) {
        require(value instanceof JSONArray, "Expected array in brew payload");
        return (JSONArray) value;
    }

    private static JSONObject parseObject(String json, int max) { return object(parse(json, max)); }

    private static Object parse(String json, int max) {
        require(json != null && json.length() <= max, "Invalid brew payload size");
        // Bound recursive parsing even if a bad database page contains a deeply nested value.
        int depth = 0;
        boolean quoted = false;
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (quoted && c == '\\') i++;
            else if (c == '"') quoted = !quoted;
            else if (!quoted && (c == '[' || c == '{')) require(++depth <= 4, "Invalid brew payload depth");
            else if (!quoted && (c == ']' || c == '}')) require(--depth >= 0, "Invalid brew payload depth");
            else if (!quoted && c != ',' && c != ':') {
                // JSONTokener also accepts unquoted strings and single quotes. Refuse them before
                // recursion so malformed tokens cannot mask deeper levels from the depth check.
                int end = i + 1;
                if (c == '-' || (c >= '0' && c <= '9')) {
                    while (end < json.length() && "0123456789.eE+-".indexOf(json.charAt(end)) >= 0) end++;
                } else if (json.startsWith("true", i) || json.startsWith("null", i)) end = i + 4;
                else if (json.startsWith("false", i)) end = i + 5;
                else throw new IllegalArgumentException("Invalid brew JSON");
                require(end < json.length() && ",]}".indexOf(json.charAt(end)) >= 0, "Invalid brew JSON");
                i = end - 1;
            }
        }
        require(!quoted && depth == 0, "Invalid brew JSON");
        try {
            JSONTokener parser = new JSONTokener(json);
            Object value = parser.nextValue();
            require((value instanceof JSONObject || value instanceof JSONArray)
                    && parser.nextClean() == 0 && json.equals(value.toString()), "Invalid brew payload encoding");
            return value;
        } catch (JSONException e) {
            throw new IllegalArgumentException("Invalid brew JSON");
        }
    }

    private static void put(JSONObject json, String key, Object value) {
        try {
            json.put(key, value);
        } catch (JSONException e) {
            throw new IllegalArgumentException("Invalid brew field: " + key);
        }
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new IllegalArgumentException(message);
    }

    private static IllegalStateException damaged(String part, Exception cause) {
        return new IllegalStateException("Cannot read local brew " + part + "; no reset performed", cause);
    }
}
