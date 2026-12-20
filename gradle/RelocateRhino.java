import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

public class RelocateRhino {
    private static final String OLD_INTERNAL = "org/mozilla/";
    private static final String NEW_INTERNAL = "com/smartbuilder/shaded/mozilla/";
    private static final String OLD_PKG = "org.mozilla.";
    private static final String NEW_PKG = "com.smartbuilder.shaded.mozilla.";

    public static void main(String[] args) throws Exception {
        if (args.length != 3) {
            throw new IllegalArgumentException("Usage: RelocateRhino <inputJar> <rhinoJar> <outputJar>");
        }
        File inFile = new File(args[0]);
        File rhinoFile = new File(args[1]);
        File outFile = new File(args[2]);
        File parent = outFile.getParentFile();
        if (parent != null) {
            parent.mkdirs();
        }

        Remapper remapper = new Remapper() {
            @Override
            public String map(String internalName) {
                if (internalName != null && internalName.startsWith(OLD_INTERNAL)) {
                    return NEW_INTERNAL + internalName.substring(OLD_INTERNAL.length());
                }
                return super.map(internalName);
            }

            @Override
            public Object mapValue(Object value) {
                if (value instanceof String s && (s.contains(OLD_INTERNAL) || s.contains(OLD_PKG))) {
                    return s.replace(OLD_INTERNAL, NEW_INTERNAL).replace(OLD_PKG, NEW_PKG);
                }
                return super.mapValue(value);
            }
        };

        Set<String> seen = new HashSet<>();
        try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(outFile)))) {
            try (ZipFile zip = new ZipFile(inFile)) {
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    String name = entry.getName();
                    if (name.startsWith("META-INF/jarjar/rhino") || name.equals("META-INF/jarjar/metadata.json")) {
                        continue;
                    }
                    if (!seen.add(name)) {
                        continue;
                    }
                    if (entry.isDirectory()) {
                        zos.putNextEntry(new ZipEntry(name));
                        zos.closeEntry();
                        continue;
                    }
                    byte[] bytes;
                    try (InputStream is = zip.getInputStream(entry)) {
                        bytes = is.readAllBytes();
                    }
                    if (name.endsWith(".class")) {
                        bytes = remapClassBytes(bytes, remapper);
                    }
                    zos.putNextEntry(new ZipEntry(name));
                    zos.write(bytes);
                    zos.closeEntry();
                }
            }

            try (ZipFile zip = new ZipFile(rhinoFile)) {
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    String name = entry.getName();
                    if (name.equals("META-INF/MANIFEST.MF") || name.endsWith("/")) {
                        continue;
                    }
                    if (name.startsWith("META-INF/services/")) {
                        String newName = name.replace(OLD_PKG, NEW_PKG);
                        if (!seen.add(newName)) {
                            continue;
                        }
                        byte[] raw;
                        try (InputStream is = zip.getInputStream(entry)) {
                            raw = is.readAllBytes();
                        }
                        String text = new String(raw, StandardCharsets.UTF_8).replace(OLD_PKG, NEW_PKG);
                        zos.putNextEntry(new ZipEntry(newName));
                        zos.write(text.getBytes(StandardCharsets.UTF_8));
                        zos.closeEntry();
                        continue;
                    }
                    if (name.startsWith(OLD_INTERNAL)) {
                        String newName = NEW_INTERNAL + name.substring(OLD_INTERNAL.length());
                        if (!seen.add(newName)) {
                            continue;
                        }
                        byte[] bytes;
                        try (InputStream is = zip.getInputStream(entry)) {
                            bytes = is.readAllBytes();
                        }
                        if (newName.endsWith(".class")) {
                            bytes = remapClassBytes(bytes, remapper);
                        }
                        zos.putNextEntry(new ZipEntry(newName));
                        zos.write(bytes);
                        zos.closeEntry();
                    }
                }
            }
        }
    }

    private static byte[] remapClassBytes(byte[] bytes, Remapper remapper) {
        ClassReader reader = new ClassReader(bytes);
        ClassWriter writer = new ClassWriter(0);
        reader.accept(new ClassRemapper(writer, remapper), 0);
        return writer.toByteArray();
    }
}
