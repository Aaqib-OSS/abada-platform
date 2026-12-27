import React, { useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import { AlertTriangle, CheckCircle, Download, FolderInput, Loader2, X } from 'lucide-react';
import {
  ProjectAPI, ProjectImportAction, ProjectImportConflictError, ProjectImportResult,
} from '@/api/projects';

/**
 * Git sync G1: export the project as a ZIP of its folder, and import such a
 * folder back. Import always runs a dry run first and shows what it would do;
 * nothing is written until the user confirms, and a conflict writes nothing.
 */
interface ProjectArchiveControlsProps {
  projectId: string;
  disabled?: boolean;
  /** A Git-managed project takes files from its branch only; export stays available. */
  canImport?: boolean;
  onImported: () => void;
}

const ACTION_LABELS: Record<ProjectImportAction, string> = {
  CREATE: 'New',
  UPDATE: 'Updated',
  UNCHANGED: 'Unchanged',
  KEEP_STUDIO: 'Kept (changed in Studio)',
  CONFLICT: 'Conflict',
};

const download = (blob: Blob, fileName: string): void => {
  const url = URL.createObjectURL(blob);
  const link = document.createElement('a');
  link.href = url;
  link.download = fileName;
  document.body.appendChild(link);
  link.click();
  link.remove();
  setTimeout(() => URL.revokeObjectURL(url), 0);
};

type ReviewState =
  | { kind: 'plan'; file: File; plan: ProjectImportResult; replace: string[] }
  | { kind: 'conflicts'; file: File; message: string; conflicts: { path: string; reason: string }[] }
  | { kind: 'done'; result: ProjectImportResult };

const countByAction = (result: ProjectImportResult): Partial<Record<ProjectImportAction, number>> => {
  const counts: Partial<Record<ProjectImportAction, number>> = {};
  for (const entry of result.entries) counts[entry.action] = (counts[entry.action] ?? 0) + 1;
  return counts;
};

const isProcess = (entry: { type: string }): boolean => entry.type === 'DOCUMENT';

/** What an import did, in one sentence. */
const outcome = (result: ProjectImportResult): string => {
  const counts = countByAction(result);
  const parts = ([['CREATE', 'added'], ['UPDATE', 'updated'], ['UNCHANGED', 'already up to date'],
    ['KEEP_STUDIO', 'kept as changed in Studio']] as const)
    .filter(([action]) => counts[action])
    .map(([action, label]) => `${counts[action]} ${label}`);
  return parts.length ? `Files: ${parts.join(', ')}.` : 'The folders were created.';
};

export const ProjectArchiveControls: React.FC<ProjectArchiveControlsProps> = ({
  projectId, disabled = false, canImport = true, onImported,
}) => {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [review, setReview] = useState<ReviewState | null>(null);
  const input = useRef<HTMLInputElement>(null);

  const guard = async (operation: () => Promise<void>, file?: File): Promise<void> => {
    if (busy) return;
    setBusy(true);
    setError(null);
    try {
      await operation();
    } catch (reason) {
      if (file && reason instanceof ProjectImportConflictError) {
        setReview({ kind: 'conflicts', file, message: reason.message, conflicts: reason.conflicts });
      } else {
        setError(reason instanceof Error ? reason.message : String(reason));
      }
    } finally {
      setBusy(false);
    }
  };

  const exportProject = (): Promise<void> => guard(async () => {
    const { blob, fileName } = await ProjectAPI.exportArchive(projectId);
    download(blob, fileName);
  });

  const planImport = (file: File, replace: string[] = []): Promise<void> => guard(async () => {
    const plan = await ProjectAPI.importArchive(projectId, file, true, replace);
    setReview({ kind: 'plan', file, plan, replace });
  }, file);

  const confirmImport = (file: File, replace: string[]): Promise<void> => guard(async () => {
    const result = await ProjectAPI.importArchive(projectId, file, false, replace);
    setReview({ kind: 'done', result });
    onImported();
  }, file);

  const renderSummary = (result: ProjectImportResult): React.ReactElement => {
    const counts = countByAction(result);
    const changed = result.entries.filter((entry) => entry.action !== 'UNCHANGED');
    return (
      <div className="space-y-3 text-xs text-linen">
        <ul className="grid grid-cols-2 gap-1.5">
          {(Object.keys(ACTION_LABELS) as ProjectImportAction[])
            .filter((action) => counts[action])
            .map((action) => (
              <li key={action} className="bg-charcoal border border-hairline rounded-lg px-2.5 py-1.5">
                {ACTION_LABELS[action]}: <strong>{counts[action]}</strong>
              </li>
            ))}
          {result.createdFolders.length > 0 && (
            <li className="bg-charcoal border border-hairline rounded-lg px-2.5 py-1.5">
              New folders: <strong>{result.createdFolders.length}</strong>
            </li>
          )}
        </ul>
        {changed.length > 0 && (
          <ul className="max-h-48 overflow-auto space-y-1 font-mono text-[11px]">
            {changed.map((entry) => (
              <li key={entry.path} title={entry.reason ?? undefined}>
                <span className="text-sand">{ACTION_LABELS[entry.action]}</span> {entry.path}
              </li>
            ))}
          </ul>
        )}
        {result.ignored.length > 0 && (
          <p className="text-[11px] text-sand">
            Ignored (outside the project folders): {result.ignored.join(', ')}
          </p>
        )}
        {result.notInImport.length > 0 && (
          <p className="text-[11px] text-sand">
            {result.notInImport.length} file(s) in Studio are not in the folder; they stay as they are.
          </p>
        )}
      </div>
    );
  };

  const renderDone = (result: ProjectImportResult): React.ReactElement => {
    const written = result.entries.filter((entry) => entry.action === 'CREATE' || entry.action === 'UPDATE');
    const toDeploy = written.filter(isProcess).length;
    return (
      <div className="space-y-4">
        <div role="status" className="flex items-start gap-3 rounded-xl border border-mineral-teal/40 bg-mineral-teal/10 p-4">
          <CheckCircle className="w-8 h-8 shrink-0 text-mineral-teal" />
          <div className="space-y-1">
            <p className="text-sm font-semibold text-linen">Import successful</p>
            <p className="text-xs text-sand">{outcome(result)}</p>
          </div>
        </div>
        {written.length > 0 && (
          <ul className="max-h-48 overflow-auto space-y-1 font-mono text-[11px] text-linen">
            {written.map((entry) => (
              <li key={entry.path} className="flex items-center gap-2">
                <CheckCircle className="w-3.5 h-3.5 shrink-0 text-mineral-teal" />
                <span className="break-all">{entry.path}</span>
                <span className="ml-auto shrink-0 text-sand">{ACTION_LABELS[entry.action]}</span>
              </li>
            ))}
          </ul>
        )}
        {toDeploy > 0 && (
          <p className="rounded-xl border border-saffron/40 px-3 py-2 text-xs text-saffron">
            Next step: {toDeploy === 1 ? '1 process is imported but not deployed yet. Open it'
              : `${toDeploy} processes are imported but not deployed yet. Open each one`} and
            use <strong>Deploy &amp; Start</strong>. Until then, new instances use the previous version, if there is one.
          </p>
        )}
      </div>
    );
  };

  const renderReview = (): React.ReactElement | null => {
    if (!review) return null;
    const title = review.kind === 'conflicts' ? 'Import refused' : 'Import project folder';
    return (
      <div className="fixed inset-0 z-40 bg-black/70 backdrop-blur-sm flex items-center justify-center p-4">
        <div role="dialog" aria-label={title}
          className="bg-mocha border border-hairline rounded-2xl w-full max-w-lg p-5 shadow-warm-lg space-y-4">
          <div className="flex items-center justify-between border-b border-hairline pb-3">
            <div className="flex items-center gap-2 text-mineral-teal">
              {review.kind === 'conflicts'
                ? <AlertTriangle className="w-5 h-5 text-desert-rose" />
                : <FolderInput className="w-5 h-5" />}
              <h2 className="font-bold text-sm text-linen">{title}</h2>
            </div>
            <button aria-label="Close" onClick={() => setReview(null)} className="text-sand hover:text-linen">
              <X className="w-4 h-4" />
            </button>
          </div>
          {review.kind === 'plan' && (
            <>
              <p className="text-[11px] text-sand">
                {review.file.name}: nothing has been written yet. {review.replace.length === 0
                  && 'Changes made in Studio since the export are never overwritten.'}
              </p>
              {review.replace.length > 0 && (
                <p role="alert" className="text-[11px] text-desert-rose">
                  Studio's copy of these files will be replaced: {review.replace.join(', ')}
                </p>
              )}
              {renderSummary(review.plan)}
            </>
          )}
          {review.kind === 'done' && renderDone(review.result)}
          {review.kind === 'conflicts' && (
            <>
              <p className="text-[11px] text-desert-rose">{review.message}</p>
              <ul className="max-h-48 overflow-auto space-y-1 font-mono text-[11px] text-linen">
                {review.conflicts.map((conflict) => (
                  <li key={conflict.path}>{conflict.path} <span className="text-sand">— {conflict.reason}</span></li>
                ))}
              </ul>
              <p className="text-[11px] text-sand">
                To take the folder's version, replace them: what was changed in Studio in these files is lost.
                Export the project first to keep a copy. You see the plan before anything is written.
              </p>
            </>
          )}
          {error && <p className="text-[11px] text-desert-rose">{error}</p>}
          <div className="flex justify-end gap-2 pt-1">
            <button onClick={() => setReview(null)}
              className={`px-4 py-2 rounded-xl text-xs font-semibold ${review.kind === 'done'
                ? 'bg-mineral-teal hover:bg-mineral-teal-bright text-[#101816]'
                : 'bg-charcoal hover:bg-mocha-hover text-sand border border-hairline'}`}>
              {review.kind === 'plan' ? 'Cancel' : review.kind === 'done' ? 'Done' : 'Close'}
            </button>
            {review.kind === 'conflicts' && (
              <>
                <button disabled={busy} onClick={() => void exportProject()}
                  className="px-4 py-2 rounded-xl text-xs font-semibold bg-charcoal hover:bg-mocha-hover text-linen border border-hairline disabled:opacity-50">
                  Export first
                </button>
                <button disabled={busy}
                  onClick={() => void planImport(review.file, review.conflicts.map((conflict) => conflict.path))}
                  className="px-4 py-2 rounded-xl text-xs font-semibold bg-desert-rose hover:opacity-90 text-[#1A1614] disabled:opacity-50">
                  Replace {review.conflicts.length} file{review.conflicts.length === 1 ? '' : 's'}…
                </button>
              </>
            )}
            {review.kind === 'plan' && (
              <button disabled={busy || review.plan.entries.every((entry) => entry.action === 'UNCHANGED'
                || entry.action === 'KEEP_STUDIO') && review.plan.createdFolders.length === 0}
                onClick={() => void confirmImport(review.file, review.replace)}
                className="px-4 py-2 rounded-xl text-xs font-semibold bg-mineral-teal hover:bg-mineral-teal-bright text-[#101816] disabled:opacity-50">
                {busy ? <Loader2 className="w-3.5 h-3.5 inline animate-spin" /> : 'Import'}
              </button>
            )}
          </div>
        </div>
      </div>
    );
  };

  return (
    <>
      <button title="Export project folder (ZIP)" aria-label="Export project folder" disabled={disabled || busy}
        onClick={() => void exportProject()}
        className="p-1 rounded hover:bg-charcoal text-sand hover:text-linen">
        <Download className="w-3.5 h-3.5" />
      </button>
      {canImport && <button title="Import project folder (ZIP)" aria-label="Import project folder" disabled={disabled || busy}
        onClick={() => input.current?.click()}
        className="p-1 rounded hover:bg-charcoal text-sand hover:text-linen">
        {busy ? <Loader2 className="w-3.5 h-3.5 animate-spin" /> : <FolderInput className="w-3.5 h-3.5" />}
      </button>}
      <input ref={input} type="file" accept=".zip,application/zip" className="hidden" data-testid="project-import-file"
        onChange={(event) => {
          const file = event.target.files?.[0];
          event.target.value = '';
          if (file) void planImport(file);
        }} />
      {error && !review && createPortal(
        <div role="alert" className="fixed bottom-4 right-4 z-40 max-w-sm text-[11px] text-desert-rose bg-mocha border border-desert-rose/30 rounded-lg px-3 py-2 shadow-warm-lg">
          {error}
          <button aria-label="Dismiss" onClick={() => setError(null)} className="ml-2 text-sand hover:text-linen">
            <X className="w-3 h-3 inline" />
          </button>
        </div>, document.body)}
      {createPortal(renderReview(), document.body)}
    </>
  );
};
