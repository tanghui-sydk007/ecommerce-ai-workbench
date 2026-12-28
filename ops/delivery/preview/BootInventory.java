import java.io.File;
import java.net.URL;
import java.nio.file.Path;
import java.util.ArrayList;

import org.springframework.boot.loader.launch.Archive;
import org.springframework.boot.loader.launch.JarLauncher;
import org.springframework.boot.loader.net.protocol.Handlers;

class BootInventory extends JarLauncher {
    BootInventory(Archive archive) throws Exception {
        super(archive);
    }

    private static void require(boolean ok) {
        if (!ok) throw new IllegalArgumentException("Unconfirmed migration inventory");
    }

    public static void main(String[] args) throws Exception {
        require(Runtime.version().feature() == 21);
        require(args.length == 3 || args.length == 4);
        Handlers.register();
        try (var archive = Archive.create(new File(args[0]))) {
            var manifest = archive.getManifest().getMainAttributes();
            require(JarLauncher.class.getName().equals(manifest.getValue("Main-Class")));
            require("io.github.aiops.workbench.WorkbenchApplication".equals(manifest.getValue("Start-Class")));
            require("4.2.1".equals(manifest.getValue("Spring-Boot-Version")));
            require("BOOT-INF/classes/".equals(manifest.getValue("Spring-Boot-Classes")));
            require("BOOT-INF/lib/".equals(manifest.getValue("Spring-Boot-Lib")));
            require("BOOT-INF/classpath.idx".equals(manifest.getValue("Spring-Boot-Classpath-Index")));
            require(manifest.getValue("Class-Path") == null);
            require(manifest.keySet().stream().noneMatch(k -> k.toString().regionMatches(true, 0, "Loader-", 0, 7)));
            var boot = new BootInventory(archive);
            // Dependencies and the outer root must contain no in-scope resources.
            // Preserve Boot's nested resource URL and the preview's extra class directory.
            var roots = new ArrayList<URL>();
            for (var url : boot.getClassPathUrls()) {
                if (url.toString().endsWith("!BOOT-INF/classes/!/")) roots.add(url);
            }
            require(roots.size() == 1);
            if (args.length == 4) roots.addFirst(Path.of(args[3]).toUri().toURL());
            MigrationInventory.verify(roots, args);
        }
    }
}
