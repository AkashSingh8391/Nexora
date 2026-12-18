/**
 * Barrel for the Smart Drive (FilesPage) sub-components.
 *
 * `FilesPage.tsx` imports each component directly from `./components/*`
 * (explicit, no barrel indirection). This index exists so other modules can
 * pull the extracted pieces in one shot: `import { DocRowMenu } from
 * '.../features/files'`. Code-organization refactor only — no behavior change.
 */
export { DocRowMenu } from './components/DocRowMenu';
export { DocDrillRow } from './components/DocDrillRow';
export { FolderDrillRow } from './components/FolderDrillRow';
export { ShareLinksModal } from './components/ShareLinksModal';
export { VersionsModal } from './components/VersionsModal';
export { CreateShareLinkModal } from './components/CreateShareLinkModal';
export { ConfirmRecycleModal } from './components/ConfirmRecycleModal';
export { MoveFolderConfirmModal } from './components/MoveFolderConfirmModal';
export { RenameModal } from './components/RenameModal';
export { TimezonePicker } from './components/TimezonePicker';
export { RetentionModal } from './components/RetentionModal';
export { RenameFolderModal } from './components/RenameFolderModal';
export { MoveFolderModal } from './components/MoveFolderModal';
export { NewFolderModal } from './components/NewFolderModal';
export { type DocRow, fmtDate, fmtSize } from './components/shared';
