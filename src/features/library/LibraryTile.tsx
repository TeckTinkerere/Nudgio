/**
 * One media item in a selectable gallery grid (Library and the reminder
 * editor's picker).
 *
 * Memoized, with every prop either a primitive, the item itself (React Query
 * keeps an unchanged item's identity across refetches) or a stable callback
 * that takes the item. Tapping one tile therefore re-renders one tile, not
 * every loaded one (DL-122). Never pass an inline callback here.
 */
import {memo} from 'react';

import {MediaTile} from '../../design-system';
import {formatEnglishUnit, useTranslation, type TranslationKey} from '../../localization';
import {thumbnailImageSource} from '../../native-client/mediaTokens';
import type {MediaKind, MediaSummary} from '../../native-client/types';
import {formatDurationAccessible, formatDurationCompact} from '../../utils';

const KIND_LABEL_KEY: Record<MediaKind, TranslationKey> = {
  video: 'library.kind.video',
  audio: 'library.kind.audio',
  image: 'library.kind.image',
  text: 'library.kind.text',
};

export interface LibraryTileProps {
  readonly item: MediaSummary;
  readonly selectionMode: boolean;
  readonly selected: boolean;
  /** Off in the picker, where how many reminders use an item is not the question. */
  readonly showReminderCount?: boolean;
  readonly onPress: (item: MediaSummary) => void;
  readonly onLongPress?: (item: MediaSummary) => void;
}

function LibraryTileView({
  item,
  selectionMode,
  selected,
  showReminderCount = true,
  onPress,
  onLongPress,
}: LibraryTileProps) {
  const t = useTranslation();
  const reminderCount = showReminderCount ? item.activeReminderCount : 0;
  const spoken = [
    t(KIND_LABEL_KEY[item.kind]),
    item.title,
    item.durationMs ? formatDurationAccessible(item.durationMs, formatEnglishUnit) : null,
    reminderCount > 0 ? `${reminderCount} active reminder${reminderCount === 1 ? '' : 's'}` : null,
    item.integrity === 'missing' ? t('library.integrity.missing') : null,
  ].filter(Boolean).join('. ');

  return (
    <MediaTile
      title={item.title}
      kind={item.kind}
      thumbnailUri={thumbnailImageSource(item.thumbnailToken)?.uri}
      durationLabel={item.durationMs ? formatDurationCompact(item.durationMs) : undefined}
      activeReminderCount={reminderCount}
      isMissing={item.integrity === 'missing'}
      selectionMode={selectionMode}
      selected={selected}
      onPress={() => onPress(item)}
      onLongPress={onLongPress ? () => onLongPress(item) : undefined}
      accessibilityLabel={spoken}
    />
  );
}

export const LibraryTile = memo(LibraryTileView);
