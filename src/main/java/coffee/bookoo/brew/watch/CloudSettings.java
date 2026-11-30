package coffee.bookoo.brew.watch;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.security.KeyStore;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Private, device-bound cloud configuration. Call off the UI thread. */
public final class CloudSettings {
    private static final String PREFS = "watch_cloud_settings";
    private static final String RECORD = "config";
    private static final String KEY_ALIAS = "coffee.bookoo.brew.watch.cloud-config-v1";
    private static final String PROVIDER = "AndroidKeyStore";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final byte VERSION = 1;
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final int MAX_BLOB_CHARS = 16384;
    private static final byte[] AAD = KEY_ALIAS.getBytes(StandardCharsets.UTF_8);
    private static final Store STORE = new Store(new AndroidKeys());

    private CloudSettings() {}

    /** Returns null only when no configuration has been saved. */
    public static CloudClient.Config load(Context context) throws IOException {
        try {
            return STORE.load(prefs(context));
        } catch (RuntimeException ignored) {
            throw loadFailure();
        }
    }

    /** Replaces all three values in one synchronous commit; never repairs corruption implicitly. */
    public static void save(Context context, CloudClient.Config config) throws IOException {
        try {
            STORE.save(prefs(context), config);
        } catch (RuntimeException ignored) {
            throw saveFailure();
        }
    }

    private static SharedPreferences prefs(Context context) {
        if (context.isDeviceProtectedStorage()) throw new IllegalStateException("Cloud settings require private app storage");
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    interface Keys {
        SecretKey find() throws Exception;
        SecretKey create() throws Exception;
    }

    private static final class AndroidKeys implements Keys {
        @Override public SecretKey find() throws Exception {
            KeyStore keyStore = KeyStore.getInstance(PROVIDER);
            keyStore.load(null);
            if (!keyStore.containsAlias(KEY_ALIAS)) return null;
            Key key = keyStore.getKey(KEY_ALIAS, null);
            if (!(key instanceof SecretKey)) throw loadFailure();
            return (SecretKey) key;
        }

        @Override public SecretKey create() throws Exception {
            KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER);
            generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                    .build());
            return generator.generateKey();
        }
    }

    // Package-local so the storage state machine can be tested with synthetic preferences and keys.
    static final class Store {
        private final Keys keys;
        private boolean commitFailed;

        Store(Keys keys) { this.keys = keys; }

        synchronized CloudClient.Config load(SharedPreferences preferences) throws IOException {
            try {
                if (commitFailed) throw loadFailure();
                String blob = readBlob(preferences);
                SecretKey key = keys.find();
                if (blob == null && key == null) return null;
                if (blob == null || key == null) throw loadFailure();
                return decrypt(blob, key);
            } catch (Exception ignored) {
                throw loadFailure();
            }
        }

        synchronized void save(SharedPreferences preferences, CloudClient.Config config) throws IOException {
            try {
                if (config == null || commitFailed) throw saveFailure();
                String existing = readBlob(preferences);
                SecretKey key = keys.find();
                if (existing != null && key != null) {
                    decrypt(existing, key); // Fail closed rather than replacing a corrupt record.
                } else if (existing == null && key == null) {
                    key = keys.create();
                } else throw saveFailure();
                String encrypted = encrypt(config, key);
                // SharedPreferences can publish a failed commit to its in-memory map before
                // reporting the disk failure. Never let that config drive uploads in this process.
                commitFailed = true;
                if (!preferences.edit().putString(RECORD, encrypted).commit()) throw saveFailure();
                commitFailed = false;
            } catch (Exception ignored) {
                throw saveFailure();
            }
        }
    }

    private static String readBlob(SharedPreferences preferences) throws IOException {
        Map<String, ?> values = preferences.getAll();
        if (values.isEmpty()) return null;
        Object blob = values.get(RECORD);
        if (values.size() != 1 || !(blob instanceof String)
                || ((String) blob).length() > MAX_BLOB_CHARS) throw loadFailure();
        return (String) blob;
    }

    private static String encrypt(CloudClient.Config config, SecretKey key) throws Exception {
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.ENCRYPT_MODE, key); // Provider generates a fresh random IV.
        byte[] iv = cipher.getIV();
        if (iv == null || iv.length != IV_BYTES) throw saveFailure();
        cipher.updateAAD(AAD);
        byte[] plain = new JSONObject().put("url", config.url).put("key", config.key)
                .put("userId", config.userId).toString().getBytes(StandardCharsets.UTF_8);
        byte[] ciphertext;
        try {
            ciphertext = cipher.doFinal(plain);
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
        byte[] blob = new byte[1 + IV_BYTES + ciphertext.length];
        blob[0] = VERSION;
        System.arraycopy(iv, 0, blob, 1, IV_BYTES);
        System.arraycopy(ciphertext, 0, blob, 1 + IV_BYTES, ciphertext.length);
        String encoded = Base64.getEncoder().encodeToString(blob);
        if (encoded.length() > MAX_BLOB_CHARS) throw saveFailure();
        return encoded;
    }

    private static CloudClient.Config decrypt(String encoded, SecretKey key) throws Exception {
        byte[] blob = Base64.getDecoder().decode(encoded);
        if (blob.length <= 1 + IV_BYTES + TAG_BITS / 8 || blob[0] != VERSION) throw loadFailure();
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, blob, 1, IV_BYTES));
        cipher.updateAAD(AAD);
        byte[] plain = cipher.doFinal(blob, 1 + IV_BYTES, blob.length - 1 - IV_BYTES);
        try {
            JSONObject json = new JSONObject(CloudClient.utf8(plain));
            Object url = json.opt("url"), apiKey = json.opt("key"), userId = json.opt("userId");
            if (json.length() != 3 || !(url instanceof String) || !(apiKey instanceof String)
                    || !(userId instanceof String)) throw loadFailure();
            return new CloudClient.Config((String) url, (String) apiKey, (String) userId);
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    private static IOException loadFailure() { return new IOException("Cloud configuration could not be read"); }
    private static IOException saveFailure() { return new IOException("Cloud configuration could not be saved"); }
}
