import {AppState} from 'react-native';

import {describeStatus} from '../../features/reminders/ReminderRow';
import {sortByStatus} from '../../features/reminders/reminderStatus';
import type {ReminderSummary} from '../../native-client/types';
import {clearIntlCache, compareText, dateTimeFormat} from '../intlCache';

const appStateListener = (AppState.addEventListener as jest.Mock).mock?.calls[0]?.[1] as
  | ((state: string) => void)
  | undefined;

afterEach(() => {
  jest.restoreAllMocks();
  clearIntlCache();
});

describe('intlCache', () => {
  const at = new Date(2026, 0, 15, 6, 15);

  it('formats exactly as an uncached formatter does', () => {
    const options = {weekday: 'long', hour: 'numeric', minute: '2-digit'} as const;
    expect(dateTimeFormat('en', options).format(at)).toBe(new Intl.DateTimeFormat('en', options).format(at));
    expect(dateTimeFormat(null, options).format(at)).toBe(new Intl.DateTimeFormat(undefined, options).format(at));
  });

  it('keeps different locales and options apart', () => {
    expect(dateTimeFormat('en', {weekday: 'long'}).format(at)).toBe('Thursday');
    expect(dateTimeFormat('en', {weekday: 'short'}).format(at)).toBe('Thu');
    expect(dateTimeFormat('de', {weekday: 'long'}).format(at)).toBe('Donnerstag');
  });

  it('builds one formatter per kind for a whole list of rows, not one per row', () => {
    const built = jest.spyOn(Intl, 'DateTimeFormat');
    const now = new Date(2026, 0, 13, 12, 0);
    for (let row = 0; row < 200; row++) {
      describeStatus({kind: 'next', at}, now, null, ((key: string) => key) as never);
    }
    expect(built.mock.calls.length).toBeLessThanOrEqual(2);
  });

  it('builds one collator for a whole sort', () => {
    const built = jest.spyOn(Intl, 'Collator');
    const labels = ['b', 'É', 'a', 'e', 'Z', 'z', '10', '9'];
    const items = labels.map(label => ({id: label, label, enabledIntent: false}) as unknown as ReminderSummary);
    const sorted = sortByStatus(items, at).map(item => item.label);
    expect(sorted).toEqual([...labels].sort((a, b) => a.localeCompare(b)));
    expect(built.mock.calls.length).toBe(1);
  });

  it('orders text the same way as localeCompare', () => {
    expect(Math.sign(compareText('a', 'B'))).toBe(Math.sign('a'.localeCompare('B')));
    expect(compareText('same', 'same')).toBe(0);
  });

  it('rebuilds after the time zone offset changes while open', () => {
    const first = dateTimeFormat('en', {hour: 'numeric'});
    expect(dateTimeFormat('en', {hour: 'numeric'})).toBe(first);
    jest.spyOn(Date.prototype, 'getTimezoneOffset').mockReturnValue(-754);
    expect(dateTimeFormat('en', {hour: 'numeric'})).not.toBe(first);
  });

  it('rebuilds when the app returns to the foreground', () => {
    const first = dateTimeFormat('en', {hour: 'numeric'});
    expect(appStateListener).toBeDefined();
    appStateListener?.('background');
    expect(dateTimeFormat('en', {hour: 'numeric'})).toBe(first);
    appStateListener?.('active');
    expect(dateTimeFormat('en', {hour: 'numeric'})).not.toBe(first);
  });
});
