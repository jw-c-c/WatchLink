package io.github.watchlink.xposed;

import com.android.tools.smali.dexlib2.AccessFlags;
import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import com.android.tools.smali.dexlib2.iface.reference.FieldReference;
import com.android.tools.smali.dexlib2.iface.reference.MethodReference;
import com.android.tools.smali.dexlib2.iface.reference.StringReference;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** PhoneService, classes11.dex. The two Map fields traded names between 17.0.10.330 and 17.0.11.300. */
record HealthBatterySymbols(String fullMethod, String beanClass, String chargeMethod, String chargeField) {
    static final String MANAGER = "com.huawei.hwdevice.phoneprocess.mgr.hwdevicestatusmgr.HwDeviceStatusPushManager";
    static final String DESCRIPTOR = "L" + MANAGER.replace('.', '/') + ";";
    static final HealthBatterySymbols NONE = new HealthBatterySymbols("", "", "", "");
    private static final String DEVICE = "Lcom/huawei/health/devicemgr/business/entity/DeviceInfo;";
    private static final Set<String> MAP_TYPES = Set.of("Ljava/util/Map;", "Ljava/util/HashMap;",
            "Ljava/util/concurrent/ConcurrentMap;", "Ljava/util/concurrent/ConcurrentHashMap;");

    void save(Map<String, String> values) {
        values.put("fullMethod", fullMethod);
        values.put("beanClass", beanClass);
        values.put("chargeMethod", chargeMethod);
        values.put("chargeField", chargeField);
    }

    static HealthBatterySymbols fromCache(Map<String, String> values) {
        return new HealthBatterySymbols(values.getOrDefault("fullMethod", ""), values.getOrDefault("beanClass", ""),
                values.getOrDefault("chargeMethod", ""), values.getOrDefault("chargeField", ""));
    }

    static HealthBatterySymbols inspect(ClassDef type) {
        if (!DESCRIPTOR.equals(type.getType())) return NONE;
        String full = "", bean = "", charge = "", field = "";
        int fullMatches = 0, chargeMatches = 0;
        for (Method method : type.getMethods()) {
            int flags = method.getAccessFlags();
            if (AccessFlags.STATIC.isSet(flags) || AccessFlags.SYNTHETIC.isSet(flags)
                    || method.getImplementation() == null) continue;
            var args = method.getParameterTypes();
            // Low battery and removal use the same signature. Only the full alert links to full_battery.
            if (AccessFlags.PRIVATE.isSet(flags) && method.getReturnType().equals("Z") && args.size() == 2
                    && DEVICE.contentEquals(args.get(0))
                    && args.get(1).toString().startsWith(DESCRIPTOR.substring(0, DESCRIPTOR.length() - 1) + "$")
                    && isFullAlert(method)) {
                fullMatches++;
                full = method.getName();
                String descriptor = args.get(1).toString();
                bean = descriptor.substring(1, descriptor.length() - 1).replace('/', '.');
            }
            if (AccessFlags.PUBLIC.isSet(flags) && method.getReturnType().equals("V")
                    && args.equals(List.of("Ljava/lang/String;", "I"))) {
                String target = chargeMap(method);
                if (target.isEmpty()) continue;
                chargeMatches++;
                charge = method.getName();
                field = target;
            }
        }
        return new HealthBatterySymbols(fullMatches == 1 ? full : "", fullMatches == 1 ? bean : "",
                chargeMatches == 1 ? charge : "", chargeMatches == 1 ? field : "");
    }

    private static boolean isFullAlert(Method method) {
        boolean log = false, link = false;
        for (var instruction : method.getImplementation().getInstructions()) {
            if (instruction instanceof ReferenceInstruction ref && ref.getReference() instanceof StringReference value) {
                log |= value.getString().startsWith("showFullBatteryNotify ");
                link |= value.getString().equals("huaweischeme://healthapp/home/device?deviceStatusParamKey=full_battery");
            }
        }
        return log && link;
    }

    private static String chargeMap(Method method) {
        Set<String> maps = new HashSet<>();
        boolean marker = false, put = false;
        for (var instruction : method.getImplementation().getInstructions()) {
            if (!(instruction instanceof ReferenceInstruction ref)) continue;
            if (ref.getReference() instanceof StringReference value) {
                marker |= value.getString().startsWith("putChargeByIdentify");
            } else if (instruction.getOpcode() == Opcode.SGET_OBJECT && ref.getReference() instanceof FieldReference f
                    && DESCRIPTOR.equals(f.getDefiningClass()) && MAP_TYPES.contains(f.getType())) {
                maps.add(f.getName());
            } else if (ref.getReference() instanceof MethodReference call && MAP_TYPES.contains(call.getDefiningClass())
                    && call.getName().equals("put")
                    && call.getParameterTypes().equals(List.of("Ljava/lang/Object;", "Ljava/lang/Object;"))
                    && call.getReturnType().equals("Ljava/lang/Object;")) {
                put = true;
            }
        }
        return marker && put && maps.size() == 1 ? maps.iterator().next() : "";
    }
}
