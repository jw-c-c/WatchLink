package io.github.watchlink.xposed;
import org.junit.*;
import java.util.*;
import java.util.zip.ZipFile;
import java.io.*;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import static org.junit.Assert.*;

public class InlinePanelTest {
    @Test public void realFunctionCardUsesVerifiedBindSignature() throws Exception {
        String path=System.getenv("WATCHLINK_PANEL_APK");
        Assume.assumeNotNull(path);
        var resolver=new OHealthPanelSymbols();
        var hits=new HashMap<String,Set<String>>();
        for (String k:OHealthPanelSymbols.KEYS) hits.put(k,new HashSet<>());
        var binders=new HashSet<String>();
        String base="Lcom/heytap/sporthealth/blib/adapter/";
        try (var zip=new ZipFile(path);var in=new BufferedInputStream(zip.getInputStream(zip.getEntry("classes14.dex")))) {
            for (var c:DexBackedDexFile.fromInputStream(null,in).getClasses()) {
                resolver.collect(c);
                for(var m:c.getMethods()) if(m.getName().equals("onBindViewHolder") && m.getReturnType().equals("V") &&
                        m.getParameterTypes().equals(List.of(base+"holder/JViewHolder;","I","Ljava/util/List;",base+"face/OnViewClickListener;")))
                    binders.add(c.getType().substring(1,c.getType().length()-1).replace('/','.'));
            }
        }
        resolver.finish(hits);
        assertEquals(1,hits.get("PanelFunctionCard").size());
        assertTrue(binders.containsAll(hits.get("PanelFunctionCard")));
    }
    @Test public void nativeSettingsRowMatchesActualApk() throws Exception {
        String path=System.getenv("WATCHLINK_PANEL_APK");
        Assume.assumeNotNull(path);
        String type="L"+TileDashboard.ROW.replace('.','/')+";";
        boolean constructor=false,jump=false;
        try (var zip=new ZipFile(path);var in=new BufferedInputStream(zip.getInputStream(zip.getEntry("classes13.dex")))) {
            for (var c:DexBackedDexFile.fromInputStream(null,in).getClasses()) if (type.equals(c.getType())) {
                assertEquals("Landroid/widget/FrameLayout;",c.getSuperclass());
                for (var m:c.getMethods()) {
                    if (!m.getReturnType().equals("V") || (m.getAccessFlags()&1)==0) continue;
                    if (m.getName().equals("<init>") && m.getParameterTypes().equals(List.of(
                        "Landroid/content/Context;","Ljava/lang/String;","Ljava/lang/String;","Z"))) constructor=true;
                    if (m.getName().equals("e") && (m.getAccessFlags()&8)!=0 &&
                            m.getParameterTypes().equals(List.of(type))) jump=true;
                }
            }
        }
        assertTrue(constructor);
        assertTrue(jump);
    }
}
