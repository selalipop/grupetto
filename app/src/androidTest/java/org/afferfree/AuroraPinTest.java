package org.afferfree;

import android.content.Context;
import android.content.ContextWrapper;
import android.os.Build;
import android.util.AtomicFile;

import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;

import java.io.File;
import java.security.KeyStore;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

public class AuroraPinTest {
    @Test public void verifierSurvivesReopenAndCannotBeReplacedWithoutThePin() throws Exception {
        assumeTrue(Build.VERSION.SDK_INT >= 26);
        Context test = new ContextWrapper(InstrumentationRegistry.getInstrumentation().getTargetContext()) {
            @Override public String getPackageName() {
                return InstrumentationRegistry.getInstrumentation().getContext().getPackageName();
            }
            @Override public File getNoBackupFilesDir() {
                return getBaseContext().getDir("aurora-pin-test", Context.MODE_PRIVATE);
            }
        };
        assertTrue(test.getPackageName().endsWith(".test"));
        AtomicFile data = new AtomicFile(new File(test.getNoBackupFilesDir(), "aurora-pin"));
        KeyStore keys = KeyStore.getInstance("AndroidKeyStore");
        keys.load(null);
        String alias = test.getPackageName() + ".aurora.pin.v1";
        data.delete();
        byte[] pin = {0, 3, 4, 5}, other = {6, 7, 8, 9};
        try {
            AuroraPin store = new AuroraPin(test);
            assertFalse(store.configured());
            assertEquals(AuroraPin.Result.MISMATCH, store.set(null, pin, other));
            assertFalse(store.configured());
            assertEquals(AuroraPin.Result.OK, store.set(null, pin, pin));
            assertTrue(store.configured());
            assertNull(keys.getKey(alias, null).getEncoded());
            assertEquals(AuroraPin.Result.EXISTS, store.set(null, other, other));
            assertEquals(AuroraPin.Result.INVALID, store.set(other, other, other));
            assertEquals(AuroraPin.Result.OK, new AuroraPin(test).verify(pin));
            assertEquals(AuroraPin.Result.OK, store.set(pin, other, other));
            assertEquals(AuroraPin.Result.OK, new AuroraPin(test).verify(other));
            for (int i = 0; i < 4; i++) assertEquals(AuroraPin.Result.INVALID, store.verify(pin));
            assertEquals(AuroraPin.Result.WAIT, store.verify(pin));
            assertEquals(AuroraPin.Result.WAIT, new AuroraPin(test).verify(other));
            assertEquals(AuroraPin.Result.WAIT, store.set(other, pin, pin));
        } finally {
            data.delete();
            keys.deleteEntry(alias);
        }
    }
}
