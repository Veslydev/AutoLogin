package dev.vesly.autologin.nativeimage;

import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.nativeimage.hosted.RuntimeReflection;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarFile;

/** Registers the core's non-translation packages for the experimental fixed-protocol image. */
public final class LoopbackReflection implements Feature {
    private static final List<String> PACKAGES = List.of(
        "com/viaversion/nbt/", "com/zenith/database/dto/", "com/zenith/event/", "com/zenith/feature/api/",
        "com/zenith/feature/queue/mcping/", "com/zenith/terminal/", "com/zenith/util/config/"
    );

    @Override public void beforeAnalysis(BeforeAnalysisAccess access) {
        String core = System.getProperty("autologin.native.core");
        try (var jar = new JarFile(Path.of(core).toFile())) {
            var entries = jar.entries();
            while (entries.hasMoreElements()) {
                String path = entries.nextElement().getName();
                if (!path.endsWith(".class") || PACKAGES.stream().noneMatch(path::startsWith)) continue;
                var type = access.getApplicationClassLoader().loadClass(path.substring(0, path.length() - 6).replace('/', '.'));
                access.registerAsUsed(type);
                RuntimeReflection.register(type);
                RuntimeReflection.register(type.getDeclaredFields());
                RuntimeReflection.register(type.getDeclaredConstructors());
                RuntimeReflection.register(type.getDeclaredMethods());
            }
        } catch (IOException | ClassNotFoundException failure) {
            throw new IllegalStateException("Could not register the pinned Zenith core", failure);
        }
    }
}
