package io.github.watchlink.xposed;

import android.content.Context;
import androidx.annotation.RequiresApi;
import java.util.Arrays;

/** Contracts verified against Health 15.1.4.340 only. */
@RequiresApi(34)
final class Health15Support {
    private Health15Support() {}

    static boolean matches(Context app) {
        try {
            if (!"com.huawei.health".equals(app.getPackageName())) return false;
            var info = app.getPackageManager().getPackageInfo(app.getPackageName(), 0);
            return "15.1.4.340".equals(info.versionName) && info.getLongVersionCode() == 1500104340L;
        } catch (Exception unavailable) { return false; }
    }

    // Use the host WearEngine builder, validate the read-only query before reusing its bytes.
    static byte[] chargeQuery(AlarmObserverInstaller installer) throws ReflectiveOperationException {
        Class<?> command = installer.target("com.huawei.datatype.DeviceCommand");
        var build = installer.staticMethod(installer.target("txf"), "c", command, String.class);
        build.setAccessible(true);
        Object request = build.invoke(null, "chargeStatus");
        if (request == null || !Integer.valueOf(53).equals(installer.method(command, "getServiceID", int.class, false).invoke(request))
                || !Integer.valueOf(2).equals(installer.method(command, "getCommandID", int.class, false).invoke(request)))
            throw new NoSuchMethodException("WearEngine query");
        byte[] payload = (byte[]) installer.method(command, "getDataContent", byte[].class, false).invoke(request);
        if (!Arrays.equals(payload, new byte[]{1,1,4,2,1,7}))
            throw new NoSuchMethodException("WearEngine chargeStatus");
        return payload.clone();
    }

    static boolean monitorFrame(byte[] frame) {
        return frame != null && frame.length >= 5 && frame[0] == 53 && frame[1] == 2;
    }

    // tua.c(DeviceInfo, byte[]) reads subcommand, event and value. Only query responses
    // (5) and reports (3) carry status. Reject subscription ACKs and malformed values.
    static int chargeValue(byte[] frame) {
        if (!monitorFrame(frame) || frame.length > 20) return -1;
        int seen = 0, action = -1, event = -1, value = -1;
        for (int pos = 2; pos < frame.length;) {
            if (pos + 2 > frame.length) return -1;
            int tag = frame[pos++] & 255, len = frame[pos++] & 255;
            if (tag < 1 || tag > 3 || (seen & (1 << tag)) != 0
                    || len < 1 || len > 4 || pos + len > frame.length) return -1;
            seen |= 1 << tag;
            int number = 0;
            for (int n = 0; n < len; n++) number = (number << 8) | (frame[pos++] & 255);
            if (tag == 1) action = number;
            if (tag == 2) event = number;
            if (tag == 3) value = number;
        }
        return (action == 3 || action == 5) && event == 7 && (value == 0 || value == 1) ? value : -1;
    }
}
