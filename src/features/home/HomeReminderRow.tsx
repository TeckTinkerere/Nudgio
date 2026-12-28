/**
 * One swipeable reminder on Home.
 *
 * Memoized, and handed its status as plain text rather than `now`: Home
 * refreshes `now` on every visit, which used to re-render every row even
 * when no wording changed. Callbacks take the reminder so they can stay
 * stable. Switching one reminder re-renders that row only (DL-122).
 */
import {memo} from 'react';
import {StyleSheet, View} from 'react-native';

import {SwipeableRow} from '../../design-system';
import {spacing} from '../../design-system/tokens';
import {useTranslation} from '../../localization';
import type {ReminderSummary, UUID} from '../../native-client/types';
import {ReminderRow} from '../reminders/ReminderRow';
import type {ReminderStatus} from '../reminders/reminderStatus';

export interface HomeReminderRowProps {
  readonly reminder: ReminderSummary;
  readonly statusKind: ReminderStatus['kind'];
  readonly statusText: string;
  readonly onOpen: (id: UUID) => void;
  readonly onToggle: (id: UUID, enabled: boolean) => void;
  readonly onDelete: (reminder: ReminderSummary) => void;
}

function HomeReminderRowView({
  reminder,
  statusKind,
  statusText,
  onOpen,
  onToggle,
  onDelete,
}: HomeReminderRowProps) {
  const t = useTranslation();
  return (
    <SwipeableRow
      actionLabel={t('reminders.list.deleteAction', {label: reminder.label})}
      actionIcon="delete"
      onAction={() => onDelete(reminder)}>
      <View style={styles.row}>
        <ReminderRow
          reminder={reminder}
          statusKind={statusKind}
          statusText={statusText}
          onOpen={() => onOpen(reminder.id)}
          onToggle={enabled => onToggle(reminder.id, enabled)}
        />
      </View>
    </SwipeableRow>
  );
}

export const HomeReminderRow = memo(HomeReminderRowView);

const styles = StyleSheet.create({row: {marginBottom: spacing.xs}});
