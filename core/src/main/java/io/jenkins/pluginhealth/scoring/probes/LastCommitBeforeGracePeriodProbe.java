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

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

import io.jenkins.pluginhealth.scoring.model.Plugin;
import io.jenkins.pluginhealth.scoring.model.ProbeResult;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.treewalk.filter.PathFilter;
import org.eclipse.jgit.util.io.DisabledOutputStream;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Records the last relevant first-parent commit outside the release grace period.
 * The ordinary last-commit probe still supplies the actual latest date to other probes.
 */
@Component
@Order(LastCommitDateProbe.ORDER + 1)
public class LastCommitBeforeGracePeriodProbe extends Probe {
    public static final String KEY = "last-commit-before-grace-period";
    public static final Duration GRACE_PERIOD = Duration.ofDays(7);
    public static final String NO_COMMIT = "No commit outside the release grace period.";
    private final Clock clock;

    public LastCommitBeforeGracePeriodProbe() {
        this(Clock.systemUTC());
    }

    LastCommitBeforeGracePeriodProbe(Clock clock) {
        this.clock = clock;
    }

    @Override
    protected ProbeResult doApply(Plugin plugin, ProbeContext context) {
        if (context.getScmRepository().isEmpty()) {
            return error("There is no local repository for plugin " + plugin.getName() + ".");
        }
        final Instant cutoff = clock.instant().minus(GRACE_PERIOD);
        final String folder = context.getScmFolderPath()
                .map(path -> path.normalize().toString())
                .orElse("");
        try (Git git = Git.open(context.getScmRepository().get().toFile());
                RevWalk walk = new RevWalk(git.getRepository());
                DiffFormatter diff = new DiffFormatter(DisabledOutputStream.INSTANCE)) {
            final ObjectId head = git.getRepository().resolve(Constants.HEAD);
            if (head == null) {
                return error("Last commit cannot be extracted from an empty repository.");
            }
            walk.setFirstParent(true);
            final RevCommit latest = walk.parseCommit(head);
            walk.markStart(latest);
            diff.setRepository(git.getRepository());
            if (!folder.isBlank()) {
                final String path = folder.replace('\\', '/');
                try (TreeWalk tree = TreeWalk.forPath(git.getRepository(), path, latest.getTree())) {
                    if (tree == null) {
                        return error("The plugin subfolder does not exist in the repository.");
                    }
                }
                diff.setPathFilter(PathFilter.create(path));
            }
            for (RevCommit commit : walk) {
                final Instant date = commit.getCommitterIdent().getWhenAsInstant();
                if (date.isAfter(cutoff)) {
                    continue;
                }
                if (!folder.isBlank()) {
                    final RevCommit parent =
                            commit.getParentCount() == 0 ? null : walk.parseCommit(commit.getParent(0));
                    if (diff.scan(parent == null ? null : parent.getTree(), commit.getTree())
                            .isEmpty()) {
                        continue;
                    }
                }
                return success(DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(date.atOffset(ZoneOffset.UTC)));
            }
            return success(NO_COMMIT);
        } catch (IOException ex) {
            return error("Could not access the plugin repository.");
        }
    }

    @Override
    public String key() {
        return KEY;
    }

    @Override
    public String getDescription() {
        return "Register the last first-parent commit outside the 7-day release grace period";
    }

    @Override
    public long getVersion() {
        return 1;
    }
}
