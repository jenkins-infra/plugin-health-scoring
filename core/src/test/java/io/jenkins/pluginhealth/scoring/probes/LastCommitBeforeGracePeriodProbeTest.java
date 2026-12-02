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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;

import io.jenkins.pluginhealth.scoring.model.Plugin;
import io.jenkins.pluginhealth.scoring.model.ProbeResult;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.CommitBuilder;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LastCommitBeforeGracePeriodProbeTest extends AbstractProbeTest<LastCommitBeforeGracePeriodProbe> {
    private static final Instant NOW = Instant.parse("2026-12-03T12:00:00Z");
    private static final Instant CUTOFF = NOW.minus(LastCommitBeforeGracePeriodProbe.GRACE_PERIOD);
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @TempDir
    Path directory;

    @Override
    LastCommitBeforeGracePeriodProbe getSpy() {
        return spy(new LastCommitBeforeGracePeriodProbe(CLOCK));
    }

    private ProbeContext context() {
        final ProbeContext context = mock(ProbeContext.class);
        when(context.getScmRepository()).thenReturn(Optional.of(directory));
        when(context.getScmFolderPath()).thenReturn(Optional.empty());
        return context;
    }

    private RevCommit commit(Git git, String path, Instant authorDate, Instant committerDate) throws Exception {
        final Path file = directory.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, committerDate.toString());
        git.add().addFilepattern(path).call();
        return git.commit()
                .setSign(false)
                .setMessage(path)
                .setAuthor(new PersonIdent("Author", "author@example.com", authorDate, ZoneOffset.UTC))
                .setCommitter(new PersonIdent("Committer", "committer@example.com", committerDate, ZoneOffset.UTC))
                .call();
    }

    @Test
    void ignoresFreshCommitsButKeepsThePreviousMainlineDate() throws Exception {
        final Instant previous = CUTOFF.minusSeconds(1);
        try (Git git = Git.init()
                .setInitialBranch("main")
                .setDirectory(directory.toFile())
                .call()) {
            commit(git, "pom.xml", previous, previous);
            commit(git, "pom.xml", NOW, NOW);
            final ProbeContext context = context();
            assertThat(getSpy().apply(mock(Plugin.class), context).message()).isEqualTo(previous.toString());
        }
    }

    @Test
    void includesACommitAtTheCutoffAndUsesItsCommitterDate() throws Exception {
        try (Git git = Git.init()
                .setInitialBranch("main")
                .setDirectory(directory.toFile())
                .call()) {
            commit(git, "pom.xml", NOW.minusSeconds(400 * 86400L), CUTOFF);
            assertThat(getSpy().apply(mock(Plugin.class), context()).message()).isEqualTo(CUTOFF.toString());
        }
    }

    @Test
    void doesNotFollowAnOldFeatureCommitThroughARecentMerge() throws Exception {
        final Instant previous = NOW.minusSeconds(10 * 365 * 86400L);
        try (Git git = Git.init()
                .setInitialBranch("main")
                .setDirectory(directory.toFile())
                .call()) {
            final RevCommit main = commit(git, "pom.xml", previous, previous);
            git.checkout().setCreateBranch(true).setName("feature").call();
            final RevCommit feature =
                    commit(git, "feature.txt", CUTOFF.minusSeconds(86400), CUTOFF.minusSeconds(86400));
            git.checkout().setName("main").call();
            final CommitBuilder merge = new CommitBuilder();
            merge.setTreeId(feature.getTree());
            merge.setParentIds(main, feature);
            merge.setAuthor(new PersonIdent("Author", "author@example.com", previous, ZoneOffset.UTC));
            merge.setCommitter(new PersonIdent("Committer", "committer@example.com", NOW, ZoneOffset.UTC));
            merge.setMessage("Merge an old branch today");
            try (var inserter = git.getRepository().newObjectInserter()) {
                final ObjectId id = inserter.insert(merge);
                inserter.flush();
                final var update = git.getRepository().updateRef("refs/heads/main");
                update.setNewObjectId(id);
                update.update();
            }
            assertThat(getSpy().apply(mock(Plugin.class), context()).message()).isEqualTo(previous.toString());
            final var afterGrace =
                    new LastCommitBeforeGracePeriodProbe(Clock.offset(CLOCK, java.time.Duration.ofDays(8)));
            assertThat(afterGrace.apply(mock(Plugin.class), context()).message())
                    .isEqualTo(NOW.toString());
        }
    }

    @Test
    void reportsWhenAllCommitsAreStillInGrace() throws Exception {
        try (Git git = Git.init()
                .setInitialBranch("main")
                .setDirectory(directory.toFile())
                .call()) {
            commit(git, "pom.xml", NOW, NOW);
            assertThat(getSpy().apply(mock(Plugin.class), context()).message())
                    .isEqualTo(LastCommitBeforeGracePeriodProbe.NO_COMMIT);
        }
    }

    @Test
    void onlyCountsChangesInThePluginSubfolder() throws Exception {
        final Instant pluginDate = CUTOFF.minusSeconds(86400);
        try (Git git = Git.init()
                .setInitialBranch("main")
                .setDirectory(directory.toFile())
                .call()) {
            commit(git, "plugin/pom.xml", pluginDate, pluginDate);
            commit(git, "other/pom.xml", CUTOFF, CUTOFF);
            final ProbeContext context = context();
            when(context.getScmFolderPath()).thenReturn(Optional.of(Path.of("plugin")));
            assertThat(getSpy().apply(mock(Plugin.class), context).message()).isEqualTo(pluginDate.toString());
        }
    }

    @Test
    void reevaluatesACommitWhenGraceExpiresWithoutAnotherCommit() throws Exception {
        try (Git git = Git.init()
                .setInitialBranch("main")
                .setDirectory(directory.toFile())
                .call()) {
            final Instant date = CUTOFF.plusSeconds(1);
            commit(git, "pom.xml", date, date);
            final Plugin plugin = mock(Plugin.class);
            final ProbeResult previous = getSpy().apply(plugin, context());
            when(plugin.getDetails()).thenReturn(Map.of(LastCommitBeforeGracePeriodProbe.KEY, previous));
            final var later =
                    new LastCommitBeforeGracePeriodProbe(Clock.offset(CLOCK, java.time.Duration.ofSeconds(1)));
            assertThat(later.apply(plugin, context()).message()).isEqualTo(date.toString());
        }
    }

    @Test
    void reportsAnErrorForAnEmptyRepository() throws Exception {
        try (Git ignored = Git.init().setDirectory(directory.toFile()).call()) {
            assertThat(getSpy().apply(mock(Plugin.class), context()).status()).isEqualTo(ProbeResult.Status.ERROR);
        }
    }

    @Test
    void reportsAnErrorWhenNoRepositoryIsAvailable() {
        final ProbeContext context = context();
        when(context.getScmRepository()).thenReturn(Optional.empty());
        assertThat(getSpy().apply(mock(Plugin.class), context).status()).isEqualTo(ProbeResult.Status.ERROR);
    }

    @Test
    void doesNotMistakeAnInvalidSubfolderForAnActiveGracePeriod() throws Exception {
        try (Git git = Git.init().setDirectory(directory.toFile()).call()) {
            commit(git, "pom.xml", CUTOFF, CUTOFF);
            final ProbeContext context = context();
            when(context.getScmFolderPath()).thenReturn(Optional.of(Path.of("missing")));
            assertThat(getSpy().apply(mock(Plugin.class), context).status()).isEqualTo(ProbeResult.Status.ERROR);
        }
    }

    @Test
    void givesANewSubfolderItsOwnGracePeriod() throws Exception {
        try (Git git = Git.init().setDirectory(directory.toFile()).call()) {
            commit(git, "other/pom.xml", CUTOFF, CUTOFF);
            commit(git, "new/plugin/pom.xml", NOW, NOW);
            final ProbeContext context = context();
            when(context.getScmFolderPath()).thenReturn(Optional.of(Path.of("new", "plugin")));
            assertThat(getSpy().apply(mock(Plugin.class), context).message())
                    .isEqualTo(LastCommitBeforeGracePeriodProbe.NO_COMMIT);
        }
    }
}
