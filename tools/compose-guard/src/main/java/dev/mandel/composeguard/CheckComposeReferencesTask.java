package dev.mandel.composeguard;

import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.Directory;
import org.gradle.api.file.RegularFile;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.tasks.CacheableTask;
import org.gradle.api.tasks.Classpath;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.TaskAction;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

@CacheableTask
public abstract class CheckComposeReferencesTask extends DefaultTask {
    @Classpath
    public abstract ListProperty<RegularFile> getJars();

    @Classpath
    public abstract ListProperty<Directory> getDirs();

    @OutputFile
    public abstract RegularFileProperty getReportFile();

    @TaskAction
    public void verify() throws IOException {
        List<File> dirs = getDirs().get().stream().map(Directory::getAsFile).toList();
        List<File> jars = getJars().get().stream().map(RegularFile::getAsFile).toList();
        ComposeReferenceScanner scanner = new ComposeReferenceScanner();
        ComposeReferenceScanner.ScanResult result = scanner.scan(dirs, jars);
        if (result.scannedClasses() == 0) {
            throw new GradleException("Compose reference check scanned 0 classes — check artifact wiring.");
        }
        List<ComposeReferenceScanner.Finding> findings = result.findings();

        File report = getReportFile().get().getAsFile();
        if (report.getParentFile() != null) {
            Files.createDirectories(report.getParentFile().toPath());
        }
        if (findings.isEmpty()) {
            Files.writeString(report.toPath(), "OK (" + result.scannedClasses() + " classes scanned)\n", StandardCharsets.UTF_8);
            return;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("Capturing ::localFn references in Compose code freeze stale state under FunctionReferenceImpl.equals():\n");
        for (ComposeReferenceScanner.Finding f : findings) {
            sb.append("  - ").append(f.format()).append('\n');
        }
        Files.writeString(report.toPath(), sb.toString(), StandardCharsets.UTF_8);
        throw new GradleException(sb.toString());
    }
}
