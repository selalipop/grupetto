package org.afferfree;

import androidx.annotation.RequiresApi;
import android.content.Context;
import android.os.SystemClock;
import android.provider.Settings;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.AtomicFile;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;

import javax.crypto.KeyGenerator;
import javax.crypto.Mac;
import javax.crypto.SecretKey;

/** Per-install local PIN. The verifier lives outside backups. The MAC key stays in Android Keystore. */
@RequiresApi(26)
final class AuroraPin {
    enum Result { OK, INVALID, WAIT, MISMATCH, EXISTS }
    private static final String STORE = "AndroidKeyStore";
    private static final String ALGORITHM = KeyProperties.KEY_ALGORITHM_HMAC_SHA256;
    private static final int MAGIC = 0x41555031;
    private final AtomicFile file;
    private final String alias;
    private final int boot;

    AuroraPin(Context context) {
        file = new AtomicFile(new File(context.getNoBackupFilesDir(), "aurora-pin"));
        alias = context.getPackageName() + ".aurora.pin.v1";
        boot = Settings.Global.getInt(context.getContentResolver(), Settings.Global.BOOT_COUNT, -1);
    }

    private record State(byte[] verifier, int errors, int boot, long retryAt) {}

    private State read() throws IOException {
        try (DataInputStream in = new DataInputStream(file.openRead())) {
            if (in.readInt() != MAGIC) throw new IOException("Invalid PIN state");
            byte[] mac = new byte[32];
            in.readFully(mac);
            State state = new State(mac, in.readInt(), in.readInt(), in.readLong());
            if (state.errors < 0 || state.retryAt < 0 || in.read() != -1) throw new IOException("Invalid PIN state");
            return state;
        } catch (FileNotFoundException missing) {
            if (file.getBaseFile().exists()) throw missing;
            return null;
        }
    }

    private void write(State state) throws IOException {
        FileOutputStream stream = file.startWrite();
        try {
            DataOutputStream out = new DataOutputStream(stream);
            out.writeInt(MAGIC);
            out.write(state.verifier);
            out.writeInt(state.errors);
            out.writeInt(state.boot);
            out.writeLong(state.retryAt);
            out.flush();
            file.finishWrite(stream);
        } catch (IOException | RuntimeException failure) {
            file.failWrite(stream);
            throw failure;
        }
        State saved = read();
        if (saved == null || saved.errors != state.errors || saved.boot != state.boot
                || saved.retryAt != state.retryAt || !MessageDigest.isEqual(state.verifier, saved.verifier)) {
            throw new IOException("PIN could not be saved");
        }
    }

    boolean configured() throws IOException { return read() != null; }

    private static boolean digits(byte[] pin) {
        if (pin == null || pin.length != 4) return false;
        for (byte digit : pin) if (digit < 0 || digit > 9) return false;
        return true;
    }

    private byte[] sign(byte[] pin, boolean create) throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance(STORE);
        store.load(null);
        SecretKey key = (SecretKey) store.getKey(alias, null);
        if (key == null && create) {
            KeyGenerator generator = KeyGenerator.getInstance(ALGORITHM, STORE);
            generator.init(new KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                    .setKeySize(256).build());
            key = generator.generateKey();
        }
        if (key == null) throw new GeneralSecurityException("PIN key unavailable");
        Mac mac = Mac.getInstance(ALGORITHM);
        mac.init(key);
        return mac.doFinal(pin);
    }

    // Run on the single credential worker. Creating a PIN can never replace a configured one.
    Result set(byte[] current, byte[] pin, byte[] confirm) throws GeneralSecurityException, IOException {
        if (!digits(pin) || !digits(confirm) || !MessageDigest.isEqual(pin, confirm)) return Result.MISMATCH;
        if (configured()) {
            if (current == null) return Result.EXISTS;
            Result check = verify(current);
            if (check != Result.OK) return check;
        } else if (current != null) return Result.INVALID;
        write(new State(sign(pin, current == null), 0, boot, 0));
        return Result.OK;
    }

    Result verify(byte[] pin) throws GeneralSecurityException, IOException {
        State state = read();
        if (state == null || !digits(pin) || boot < 0) return Result.INVALID;
        long now = SystemClock.elapsedRealtime();
        if (state.retryAt > 0 && state.boot != boot) {
            write(new State(state.verifier, state.errors, boot, now + cooldown(state.errors)));
            return Result.WAIT;
        }
        if (now < state.retryAt) return Result.WAIT;
        if (!MessageDigest.isEqual(state.verifier, sign(pin, false))) {
            int errors = Math.min(state.errors + 1, 9);
            write(new State(state.verifier, errors, boot, errors < 5 ? 0 : now + cooldown(errors)));
            return errors < 5 ? Result.INVALID : Result.WAIT;
        }
        if (state.errors != 0) write(new State(state.verifier, 0, boot, 0));
        return Result.OK;
    }

    private static long cooldown(int errors) {
        return 60_000L << Math.max(0, Math.min(4, errors - 5));
    }
}
