/*
 * MIT License
 *
 * Copyright (c) 2023-2026 Jenkins Infra
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package io.jenkins.pluginhealth.scoring.probes;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import io.jenkins.pluginhealth.scoring.model.Plugin;
import io.jenkins.pluginhealth.scoring.model.ProbeResult;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * This probe checks for deprecated @Nonnull and @CheckForNull annotations in a plugin.
 */
@Component
@Order(value = JSR305Probe.ORDER)
public class JSR305Probe extends Probe {
    public static final int ORDER = SCMLinkValidationProbe.ORDER + 100;
    public static final String KEY = "JSR-305";
    private static final Logger LOGGER = LoggerFactory.getLogger(JSR305Probe.class);

    @Override
    protected ProbeResult doApply(Plugin plugin, ProbeContext context) {
        if (context.getScmRepository().isEmpty()) {
            return this.error("There is no local repository for plugin " + plugin.getName() + ".");
        }
        final Path scmRepository = context.getScmRepository().get();

        /* The "maxDepth" is set to Integer.MAX_VALUE because a repository can have multiple modules with class files in it. We do not want to miss any ".java" file.  */
        try (Stream<Path> javaFiles = Files.find(
                scmRepository,
                Integer.MAX_VALUE,
                (path, $) -> Files.isRegularFile(path)
                        && path.getFileName().toString().endsWith(".java"))) {
            Set<String> javaFilesWithDetectedImports = javaFiles
                    .filter(this::containsImports)
                    .map(javaFile -> javaFile.getFileName().toString())
                    .collect(Collectors.toSet());

            return javaFilesWithDetectedImports.isEmpty()
                    ? this.success(String.format("%s at %s plugin.", getValidMessage(), plugin.getName()))
                    : this.success(String.format(
                            "%s at %s plugin for %s",
                            getInvalidMessage(),
                            plugin.getName(),
                            javaFilesWithDetectedImports.stream()
                                    .sorted(Comparator.naturalOrder())
                                    .collect(Collectors.joining(", "))));
        } catch (IOException | UncheckedIOException ex) {
            LOGGER.error("Could not inspect Java sources for {} during {} probe.", plugin.getName(), key(), ex);
            return this.error(String.format("Could not inspect Java sources for %s.", plugin.getName()));
        }
    }

    @Override
    public String key() {
        return KEY;
    }

    @Override
    public String getDescription() {
        return "The probe checks for deprecated annotations.";
    }

    /**
     * @return the import String that should be checked.
     */
    public String getImportToCheck() {
        return "javax.annotation";
    }

    /**
     * @return a success message.
     */
    private String getValidMessage() {
        return "Latest version of imports found";
    }

    /**
     * @return a failure message.
     */
    private String getInvalidMessage() {
        return "Deprecated imports found";
    }

    /**
     * Gets a fully qualified name of the imported class/library from an {@code import} statement.
     *
     * @param importStatement the statement from which the fully qualified name should be fetched.
     * @return a String that contains only the fully qualified name of the class/library.
     */
    private String getFullyQualifiedImportName(String importStatement) {
        return importStatement.replace("import ", "").replace(";", "").trim();
    }

    private boolean containsImports(Path javaFile) {
        try (BufferedInputStream input = new BufferedInputStream(Files.newInputStream(javaFile));
                BufferedReader reader = new BufferedReader(
                        new InputStreamReader(input, consumeByteOrderMark(input).newDecoder()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                // A source such as UTF-16 without a byte order mark must not look like an empty import list.
                if (line.indexOf('\0') >= 0) {
                    throw new IOException("Unexpected NUL in Java source");
                }
                if (line.startsWith("import")
                        && getFullyQualifiedImportName(line).startsWith(getImportToCheck())) {
                    return true;
                }
            }
            return false;
        } catch (IOException ex) {
            throw new UncheckedIOException("Could not read " + javaFile, ex);
        }
    }

    private static Charset consumeByteOrderMark(BufferedInputStream input) throws IOException {
        input.mark(3);
        int first = input.read();
        int second = input.read();
        if (first == 0xFE && second == 0xFF) {
            return StandardCharsets.UTF_16BE;
        }
        if (first == 0xFF && second == 0xFE) {
            return StandardCharsets.UTF_16LE;
        }
        if (first == 0xEF && second == 0xBB && input.read() == 0xBF) {
            return StandardCharsets.UTF_8;
        }
        input.reset();
        // Import names here are ASCII. A byte-preserving mapping also handles legacy comments in non-UTF-8 sources.
        return StandardCharsets.ISO_8859_1;
    }

    @Override
    public long getVersion() {
        return 2;
    }
}
