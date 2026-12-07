/*
 * MCreator VCS plugin
 * Copyright (C) 2020 Pylo and contributors
 * Copyright (C) 2023, Defeatomizer
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package net.mcreator.vcs.ui.actions.impl;

import net.mcreator.generator.Generator;
import net.mcreator.generator.setup.WorkspaceGeneratorSetup;
import net.mcreator.ui.action.ActionRegistry;
import net.mcreator.ui.action.impl.workspace.WorkspaceSettingsAction;
import net.mcreator.ui.dialogs.workspace.WorkspaceGeneratorSetupDialog;
import net.mcreator.ui.init.L10N;
import net.mcreator.ui.init.UIRES;
import net.mcreator.vcs.ui.dialogs.VCSCommitDialog;
import net.mcreator.vcs.util.*;
import net.mcreator.vcs.workspace.WorkspaceVCS;
import net.mcreator.workspace.TerribleWorkspaceHacks;
import net.mcreator.workspace.Workspace;
import net.mcreator.workspace.settings.WorkspaceSettings;
import net.mcreator.workspace.settings.WorkspaceSettingsChange;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.eclipse.jgit.api.CommitCommand;
import org.eclipse.jgit.api.MergeCommand;
import org.eclipse.jgit.api.ResetCommand;
import org.eclipse.jgit.merge.MergeStrategy;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.PushResult;
import org.eclipse.jgit.transport.RemoteRefUpdate;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.PushCommand;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.*;
import org.eclipse.jgit.merge.MergeMessageFormatter;
import org.eclipse.jgit.transport.CredentialsProvider;

import javax.swing.*;
import java.awt.*;
import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.Date;

public class SyncLocalWithRemoteAction extends VCSAction {

	private static final Logger LOG = LogManager.getLogger("VCS to remote");

	public SyncLocalWithRemoteAction(ActionRegistry actionRegistry) {
		super(actionRegistry, L10N.t("action.vcs.sync_with_remote_workspace"), e -> {
			actionRegistry.getMCreator().setCursor(new Cursor(Cursor.WAIT_CURSOR));

			boolean needsWorkspaceBuildAfter = false;

			// save workspace to FS first here, so the changes get detected by git
			actionRegistry.getMCreator().getFileManager().saveWorkspaceDirectlyAndWait();
			// generate base at this point too
			actionRegistry.getMCreator().getGenerator().generateBase();

			WorkspaceVCS workspaceVCS = WorkspaceVCS.getVCSWorkspace(actionRegistry.getMCreator().getWorkspace());
			Git git = workspaceVCS.getGit();

			CredentialsProvider credentialsProvider = workspaceVCS.getCredentialsProvider(
					actionRegistry.getMCreator().getWorkspaceFolder(), actionRegistry.getMCreator());
			DialogProgressMonitor monitor = new DialogProgressMonitor(actionRegistry.getMCreator(),
					L10N.t("action.vcs.sync_with_remote_workspace.title"));

			ICustomSyncHandler mergeHandler = new MCreatorWorkspaceSyncHandler(actionRegistry.getMCreator());

			Status status;
			try {
				git.add().addFilepattern(".").call();
				git.add().addFilepattern(".").setUpdate(true).call(); // stage deletions too
				status = git.status().call();
			} catch (GitAPIException ex) {
				LOG.error("Failed to update untracked files and get repo status", ex);
				actionRegistry.getMCreator().setCursor(Cursor.getDefaultCursor());
				return;
			}

			// 1) local changes MUST be committed before anything touches the working tree.
			//    If the user cancels, we abort the whole sync (previously we still went on to push).
			if (!status.getUncommittedChanges().isEmpty() || !status.getUntracked().isEmpty()) {
				String commitMessage = VCSCommitDialog.getVCSCommitDialog(actionRegistry.getMCreator(), status);
				if (commitMessage == null) {
					actionRegistry.getMCreator().setCursor(Cursor.getDefaultCursor());
					return;
				}
				try {
					CommitCommand commitCommand = git.commit().setAll(true).setMessage(commitMessage);
					try {
						commitCommand = commitCommand.setCommitter(workspaceVCS.getInfo().getUsername(),
								new PersonIdent(git.getRepository()).getEmailAddress());
					} catch (Exception ignored) {
					}
					commitCommand.call();
				} catch (Exception ex) {
					LOG.error("Failed to commit local changes, sync aborted", ex);
					showError(actionRegistry, ex);
					actionRegistry.getMCreator().setCursor(Cursor.getDefaultCursor());
					return;
				}
			}

			ObjectId localHead;
			String backupBranch = null;
			boolean mergeOk = true;
			try {
				localHead = git.getRepository().resolve(Constants.HEAD);

				// 2) safety net: a local branch pointing at our work, so nothing can ever be lost
				if (localHead != null) {
					backupBranch = "vcs-backup/" + new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date());
					git.branchCreate().setName(backupBranch).setStartPoint(localHead.getName()).call();
				}

				// 3) fetch and use the remote-tracking ref of the CURRENT branch (FETCH_HEAD may be another branch)
				DialogProgressMonitor.runTask(monitor, "SyncLocalWithRemote-Fetch",
						() -> git.fetch().setRemote("origin").setCredentialsProvider(credentialsProvider)
								.setProgressMonitor(monitor).call());
				String branch = git.getRepository().getBranch();
				Ref remoteRef = git.getRepository().findRef(Constants.R_REMOTES + "origin/" + branch);
				ObjectId remoteHead = remoteRef != null ? remoteRef.getObjectId() : null;

				if (localHead != null && remoteHead != null && !isAncestor(git, remoteHead, localHead)) {
					String mergeMessage = new MergeMessageFormatter().format(Collections.singletonList(
									new ObjectIdRef.Unpeeled(Ref.Storage.LOOSE, remoteRef.getName(), remoteHead.copy())),
							new ObjectIdRef.Unpeeled(Ref.Storage.LOOSE, Constants.R_HEADS + branch, localHead.copy()));

					Workspace localWorkspace = actionRegistry.getMCreator().getWorkspace();
					WorkspaceSettings preMergeSettings = GSONClone.deepClone(localWorkspace.getWorkspaceSettings(),
							WorkspaceSettings.class);

					needsWorkspaceBuildAfter = DialogProgressMonitor.runTask(monitor,
							"SyncLocalWithRemote-ResolveConflict",
							() -> SyncTwoRefsWithMerge.sync(git, localHead, remoteHead, mergeHandler,
									// merge exactly the ref we analysed, as a real merge (never rebase/reset)
									() -> git.merge().include(remoteHead).setCommit(true)
											.setFastForward(MergeCommand.FastForwardMode.FF)
											.setStrategy(MergeStrategy.RECURSIVE).setMessage(mergeMessage).call(),
									false).requiredCustomMergeHandler());

					TerribleWorkspaceHacks.reloadFromFS(actionRegistry.getMCreator().getWorkspace());
					if (!localWorkspace.getWorkspaceSettings().getCurrentGenerator()
							.equals(preMergeSettings.getCurrentGenerator())) {
						WorkspaceGeneratorSetup.cleanupGeneratorForSwitchTo(localWorkspace,
								Generator.GENERATOR_CACHE.get(localWorkspace.getWorkspaceSettings().getCurrentGenerator()));
						localWorkspace.switchGenerator(localWorkspace.getWorkspaceSettings().getCurrentGenerator());
						WorkspaceGeneratorSetupDialog.runSetup(actionRegistry.getMCreator(), false);
					}
					WorkspaceSettingsChange workspaceSettingsChange = new WorkspaceSettingsChange(preMergeSettings,
							localWorkspace.getWorkspaceSettings());
					if (workspaceSettingsChange.refactorNeeded())
						WorkspaceSettingsAction.refactorWorkspace(actionRegistry.getMCreator(), workspaceSettingsChange);

					// commit the merge result (conflict resolution) - this also finalises a MERGING state
					actionRegistry.getMCreator().getFileManager().saveWorkspaceDirectlyAndWait();
					git.add().addFilepattern(".").call();
					git.add().addFilepattern(".").setUpdate(true).call();
					if (git.getRepository().getRepositoryState() == RepositoryState.MERGING
							|| git.getRepository().getRepositoryState() == RepositoryState.MERGING_RESOLVED
							|| !git.status().call().isClean())
						git.commit().setAll(true).setMessage("MCreator " + mergeMessage).call();

					// 4) invariant: our local commit and the remote commit must both be in the new history
					ObjectId newHead = git.getRepository().resolve(Constants.HEAD);
					if (!isAncestor(git, localHead, newHead) || !isAncestor(git, remoteHead, newHead))
						throw new IllegalStateException("Merge result does not contain both local and remote work");
				}
			} catch (Throwable ex) {
				mergeOk = false;
				LOG.error("Sync failed, restoring local work", ex);
				restoreBackup(git, backupBranch, actionRegistry);
				JOptionPane.showMessageDialog(actionRegistry.getMCreator(),
						"La synchronisation a echoue : " + ex.getMessage() + "\n\nTon travail local a ete restaure"
								+ (backupBranch != null ? " (sauvegarde : branche " + backupBranch + ")" : "")
								+ ".\nRien n'a ete envoye sur le depot distant.",
						L10N.t("dialog.vcs.sync_with_remote_workspace.general_fail.title"), JOptionPane.ERROR_MESSAGE);
			}

			// 5) push only if everything above succeeded
			if (mergeOk) {
				try {
					DialogProgressMonitor.runTask(monitor, "SyncLocalWithRemote", () -> {
						PushCommand pushCommand = git.push();
						pushCommand.setCredentialsProvider(credentialsProvider);
						pushCommand.setProgressMonitor(monitor);
						pushCommand.setRemote("origin").add(git.getRepository().getBranch());
						Iterable<PushResult> results = pushCommand.call();
						for (PushResult result : results)
							for (RemoteRefUpdate update : result.getRemoteUpdates())
								if (update.getStatus() != RemoteRefUpdate.Status.OK
										&& update.getStatus() != RemoteRefUpdate.Status.UP_TO_DATE)
									throw new IllegalStateException(
											"Push refuse (" + update.getStatus() + "), relance la synchronisation");
						return results;
					});

					BranchTrackingStatus trackingStatus = BranchTrackingStatus.of(git.getRepository(),
							git.getRepository().getFullBranch());
					if (trackingStatus != null) {
						actionRegistry.getMCreator().getStatusBar().setPersistentMessage(
								L10N.t("statusbar.vcs.sync_with_remote_workspace.diff_message",
										trackingStatus.getAheadCount(), trackingStatus.getBehindCount()));
					}

					// everything is safely in history and pushed: the backup branch is no longer needed
					if (backupBranch != null)
						git.branchDelete().setBranchNames(backupBranch).setForce(true).call();
				} catch (Exception ex) {
					LOG.error("Failed to push to remote!", ex);
					JOptionPane.showMessageDialog(actionRegistry.getMCreator(),
							L10N.t("dialog.vcs.sync_with_remote_workspace.push_fail.message", ex.getMessage()),
							L10N.t("dialog.vcs.sync_with_remote_workspace.push_fail.title"), JOptionPane.ERROR_MESSAGE);
				}
			}

			actionRegistry.getMCreator().getWorkspacePanel().reloadWorkspaceTab();
			actionRegistry.getMCreator().setCursor(Cursor.getDefaultCursor());

			if (needsWorkspaceBuildAfter)
				actionRegistry.buildWorkspace.doAction();
		});
		setIcon(UIRES.get("16px.vcs_push"));
	}

	private static boolean isAncestor(Git git, ObjectId ancestor, ObjectId of) throws java.io.IOException {
		try (RevWalk walk = new RevWalk(git.getRepository())) {
			return walk.isMergedInto(walk.parseCommit(ancestor), walk.parseCommit(of));
		}
	}

	private static void restoreBackup(Git git, String backupBranch, ActionRegistry actionRegistry) {
		if (backupBranch == null)
			return;
		try {
			// leaves any half-done merge and puts the working tree back exactly on our committed work
			git.reset().setMode(ResetCommand.ResetType.HARD).setRef(Constants.R_HEADS + backupBranch).call();
			TerribleWorkspaceHacks.reloadFromFS(actionRegistry.getMCreator().getWorkspace());
		} catch (Exception e) {
			LOG.error("Failed to restore backup branch " + backupBranch, e);
		}
	}

	private static void showError(ActionRegistry actionRegistry, Exception ex) {
		JOptionPane.showMessageDialog(actionRegistry.getMCreator(),
				L10N.t("dialog.vcs.sync_with_remote_workspace.general_fail.message", ex.getMessage()),
				L10N.t("dialog.vcs.sync_with_remote_workspace.general_fail.title"), JOptionPane.ERROR_MESSAGE);
	}

}
