package com.github.pandorka132.git.Actions;

import com.github.pandorka132.git.Git;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.loading.FMLEnvironment;
import org.eclipse.jgit.api.ResetCommand;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.api.errors.NoHeadException;
import org.eclipse.jgit.dircache.DirCacheIterator;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.FileTreeIterator;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.treewalk.WorkingTreeIterator;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static com.github.pandorka132.git.Git.LOGGER;
import static com.github.pandorka132.git.Git.jgit;


public class GitActions {
    public static RevCommit commit(String message, CommandSourceStack source) {
        MinecraftServer server = source.getServer();
        try {
            Ref head = jgit.getRepository().exactRef(Constants.HEAD);
            if (head == null || !head.isSymbolic()) {
                throw new IllegalStateException("Cannot commit while HEAD is detached. Use /git attach first or reset to master with /git reset");
            }
        } catch (IOException e) {
            throw new RuntimeException("Failed to check HEAD state!", e);
        }

        server.saveEverything(false, true, false);

        long start = System.nanoTime();
        addFiles();
        long elapsed = System.nanoTime() - start;
        LOGGER.info("Addfiles took {} ms", elapsed / 1_000_000.0);

        start = System.nanoTime();

        RevCommit commit;
        try {
            jgit.add()
                    .addFilepattern(".")
                    .setUpdate(true)
                    .call();

            commit = Git.jgit.commit().setMessage(message).call();
        } catch (GitAPIException e) {
            throw new RuntimeException("Failed to commit! ", e);
        }
        elapsed = System.nanoTime() - start;
        LOGGER.info("Commit took {} ms", elapsed / 1_000_000.0);

        return commit;
    }
    public static void reset(CommandSourceStack source) {
        MinecraftServer server = source.getServer();
        String worldName = server.getWorldPath(LevelResource.ROOT)
                .toAbsolutePath()
                .normalize()
                .getFileName()
                .toString();

        ClientReset.begin(server, worldName, () -> {
            try {
                jgit.reset()
                        .setMode(ResetCommand.ResetType.HARD)
                        .setRef(Constants.R_HEADS + "master")
                        .call();
                jgit.getRepository().updateRef(Constants.HEAD)
                        .link(Constants.R_HEADS + "master");
            } catch (GitAPIException | IOException e) {
                throw new RuntimeException("Failed to reset!", e);
            }
        });
    }

    public static void checkout(CommandSourceStack source, RevCommit commit) {
        MinecraftServer server = source.getServer();

        if (!server.isSingleplayer()) {
            throw new IllegalStateException(
                    "World checkout is only supported in singleplayer."
            );
        }

        if (FMLEnvironment.dist != Dist.CLIENT) {
            throw new IllegalStateException(
                    "World checkout requires a client."
            );
        }

        String worldName = server.getWorldPath(LevelResource.ROOT)
                .toAbsolutePath()
                .normalize()
                .getFileName()
                .toString();

        String commitId = commit.getId().getName();

        ClientReset.begin(server, worldName, () -> {
            try {
                var repository = jgit.getRepository();
                LOGGER.info("Checkout before: target={}, HEAD={}, symbolic={}, repo={}",
                        commitId,
                        repository.resolve(Constants.HEAD),
                        repository.exactRef(Constants.HEAD).isSymbolic(),
                        repository.getDirectory());

                jgit.checkout()
                        .setName(commitId)
                        .setForced(true)
                        .call();

                jgit.reset()
                        .setMode(ResetCommand.ResetType.HARD)
                        .setRef(Constants.HEAD)
                        .call();

                LOGGER.info("Checkout after: target={}, HEAD={}, symbolic={}",
                        commitId,
                        repository.resolve(Constants.HEAD),
                        repository.exactRef(Constants.HEAD).isSymbolic());
            } catch (GitAPIException | IOException e) {
                throw new RuntimeException("Failed to checkout!", e);
            }
        });
    }

    public static void attach(CommandSourceStack source) {
        try {
            Repository repository = jgit.getRepository();
            ObjectId head = repository.resolve(Constants.HEAD);
            if (head == null) {
                throw new IllegalStateException("Cannot attach because HEAD does not point to a commit.");
            }

            ObjectId previousMaster = repository.resolve(Constants.R_HEADS + "master");
            if (previousMaster == null) {
                throw new IllegalStateException("Cannot attach because master does not point to a commit.");
            }

            if (!previousMaster.equals(head)) {
                String tagName = "abandoned/" + previousMaster.abbreviate(7).name();
                String tagRef = Constants.R_TAGS + tagName;
                Ref existingTag = repository.exactRef(tagRef);
                if (existingTag == null) {
                    try (RevWalk walk = new RevWalk(repository)) {
                        RevCommit previousCommit = walk.parseCommit(previousMaster);
                        jgit.tag()
                                .setName(tagName)
                                .setObjectId(previousCommit)
                                .call();
                    }
                } else if (!previousMaster.equals(repository.resolve(tagRef))) {
                    throw new IllegalStateException("Tag already exists but points to a different commit: " + tagName);
                }
            }

            RefUpdate masterUpdate = repository.updateRef(Constants.R_HEADS + "master");
            masterUpdate.setNewObjectId(head);
            masterUpdate.setForceUpdate(true);
            RefUpdate.Result result = masterUpdate.update();
            if (result != RefUpdate.Result.NEW
                    && result != RefUpdate.Result.FORCED
                    && result != RefUpdate.Result.NO_CHANGE) {
                throw new IOException("Failed to move master to HEAD: " + result);
            }

            repository.updateRef(Constants.HEAD)
                    .link(Constants.R_HEADS + "master");
            source.getPlayerOrException().sendSystemMessage(Component.literal(
                    "Moved master to HEAD and attached HEAD to master"
            ));
        } catch (IOException | GitAPIException | CommandSyntaxException e) {
            throw new RuntimeException(e);
        }
    }

    public static List<RevCommit> getCommits() {
        List<RevCommit> commits = new ArrayList<>();

        RevWalk walk;
        try {
            walk = (RevWalk) jgit.log()
                    .all()
                    .call();
        } catch (NoHeadException e) {
            return commits;
        } catch (GitAPIException e) {
            throw new RuntimeException("Failed to read commits!", e);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }

        try (walk) {
            for (RevCommit commit : walk) {
                commits.add(commit);
            }
        }

        return commits;
    }

    public static String getStatus() {
        Repository repository = jgit.getRepository();

        try {
            Status status = jgit.status().call();
            Ref head = repository.exactRef(Constants.HEAD);
            String branch = head != null && head.isSymbolic()
                    ? head.getTarget().getName().substring(Constants.R_HEADS.length())
                    : "Detached HEAD";

            String headCommit = formatCommit(repository, Constants.HEAD);
            String masterCommit = formatCommit(repository, Constants.R_HEADS + "master");

            int stagedChanges = status.getAdded().size()
                    + status.getChanged().size()
                    + status.getRemoved().size();
            int unstagedChanges = status.getModified().size()
                    + status.getMissing().size()
                    + status.getConflicting().size();

            return "HEAD: " + headCommit + "\n"
                    + "Branch: " + branch + "\n"
                    + "master: " + masterCommit + "\n"
                    + "Working tree: " + (status.isClean() ? "Clean" : "Modified") + "\n"
                    + "Staged changes: " + stagedChanges + "\n"
                    + "Unstaged changes: " + unstagedChanges + "\n"
                    + "Untracked files: " + status.getUntracked().size();
        } catch (GitAPIException | IOException e) {
            throw new RuntimeException("Failed to read Git status!", e);
        }
    }

    private static String formatCommit(Repository repository, String revision) throws IOException {
        ObjectId commitId = repository.resolve(revision);
        if (commitId == null) {
            return "None";
        }

        try (RevWalk walk = new RevWalk(repository)) {
            RevCommit commit = walk.parseCommit(commitId);
            return commit.getId().abbreviate(7).name() + " (" + commit.getShortMessage() + ")";
        }
    }

    public static void addFiles() {
        try {
            Set<String> untrackedFiles = getUntrackedFiles();
            if (untrackedFiles.isEmpty()) {return;}
            jgit.add().addFilepatterns(untrackedFiles).call();
            //jgit.add().addFilepattern(".").call();
        } catch (GitAPIException e) {throw new RuntimeException(e);}
    }

    public static void loadGit(Path worldDir){
        Path gitDir = worldDir.resolve(".git");

        if (Files.isDirectory(gitDir)) {
            try {
                jgit = org.eclipse.jgit.api.Git.open(worldDir.toFile());
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        } else {
            try {
                jgit = org.eclipse.jgit.api.Git.init()
                        .setDirectory(worldDir.toFile())
                        .call();
            } catch (GitAPIException e) {
                throw new RuntimeException(e);
            }
        }
    }

    public static Set<String> getUntrackedFiles() { //jgit's addFilepattern(".") is stupidly slow, so we need our own
        Set<String> untrackedFiles = new HashSet<>();

        try (TreeWalk walk = new TreeWalk(jgit.getRepository())) {
            walk.addTree(new DirCacheIterator(jgit.getRepository().readDirCache()));
            walk.addTree(new FileTreeIterator(jgit.getRepository()));
            walk.setRecursive(true);

            while (walk.next()) {
                DirCacheIterator index = walk.getTree(0, DirCacheIterator.class);
                WorkingTreeIterator workingTree = walk.getTree(1, WorkingTreeIterator.class);

                if (index == null && workingTree != null && !workingTree.isEntryIgnored()) {
                    untrackedFiles.add(walk.getPathString());
                }
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        return untrackedFiles;
    }
}
