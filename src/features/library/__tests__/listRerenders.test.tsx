/**
 * One tap must re-render one item, not every loaded one (DL-122).
 *
 * Counts real renders of the kind icon each tile/row draws, so it fails if a
 * prop passed to a memoized item stops being stable.
 */
import {act, fireEvent, screen} from '@testing-library/react-native';

import {ToastProvider} from '../../../app/toast/ToastProvider';
import {ok} from '../../../core/result/Result';
import {mockMedia, mockReminders} from '../../../mocks/fixtures';
import type {MediaSummary, ReminderSummary, UUID} from '../../../native-client/types';
import {createTestContainer, renderWithProviders} from '../../../testing';
import {HomeScreen} from '../../home/HomeScreen';
import {LibraryScreen} from '../LibraryScreen';

let mockIconRenders = 0;
let mockRefocus: () => void = () => undefined;
jest.mock('../../../design-system/icons/Icon', () => ({
  Icon: ({name}: {name: string}) => {
    if (name === 'video') {
      mockIconRenders += 1;
    }
    return null;
  },
}));

// Stable like the real hooks: the navigation object keeps its identity.
jest.mock('@react-navigation/native', () => {
  const {useEffect} = jest.requireActual('react');
  const navigation = {navigate: jest.fn(), setParams: jest.fn(), isFocused: () => true};
  const route = {params: undefined};
  return {
    useNavigation: () => navigation,
    useRoute: () => route,
    useIsFocused: () => true,
    useFocusEffect: (effect: () => void) => {
      mockRefocus = effect;
      useEffect(effect, [effect]);
    },
  };
});

const settle = () => act(async () => {
  await new Promise<void>(resolve => setTimeout(resolve, 300));
});

const rendersDuring = async (action: () => void) => {
  mockIconRenders = 0;
  action();
  await settle();
  return mockIconRenders;
};

jest.setTimeout(30_000);

const setup = async (Screen: React.ComponentType, prepare: (container: ReturnType<typeof createTestContainer>) => void) => {
  const container = createTestContainer();
  prepare(container);
  const view = renderWithProviders(
    <ToastProvider><Screen /></ToastProvider>,
    {container},
  );
  await settle();
  return {container, teardown: () => {
    view.unmount();
    container.queryClient.clear();
    container.uninstallNativeModule();
  }};
};

const page = <T,>(items: readonly T[]) => ({items, total: items.length, offset: 0, hasMore: false});

test('selecting one library item re-renders only that tile', async () => {
  const items = Array.from({length: 30}, (_, index) => ({
    ...mockMedia[0], id: `media-${index}` as UUID, title: `Clip ${index}`, kind: 'video',
    durationMs: undefined, thumbnailToken: undefined, activeReminderCount: 0, integrity: 'healthy',
  })) as unknown as MediaSummary[];
  const {teardown} = await setup(LibraryScreen, container => {
    jest.spyOn(container.client, 'libraryCommand').mockResolvedValue(
      ok({revision: 0, total: 30, unsorted: 30, unsortedCovers: [], canUndo: false, folders: []}));
    jest.spyOn(container.repositories.media, 'list').mockImplementation(async () => ok(page(items.map(item => ({...item})))));
  });

  fireEvent.press(screen.getByText('Select'));
  await settle();
  const renders = await rendersDuring(() => fireEvent.press(screen.getByText('Clip 3')));
  expect(screen.getByText('1 selected')).toBeTruthy();
  expect(renders).toBe(1);
  teardown();
});

test('switching one reminder off re-renders only that row', async () => {
  const at = new Date(Date.now() + 86_400_000).toISOString();
  let items = Array.from({length: 10}, (_, index) => ({
    ...mockReminders[0], id: `reminder-${index}` as UUID, label: `Reminder ${index}`, mediaKind: 'video',
    thumbnailToken: undefined, mediaMissing: false, enabledIntent: true, action: null,
    nextOccurrence: {id: `o-${index}`, reminderId: `reminder-${index}`, kind: 'base', scheduledAt: at, state: 'pending'},
  })) as unknown as ReminderSummary[];
  const {container, teardown} = await setup(HomeScreen, target => {
    jest.spyOn(target.repositories.reminders, 'list').mockImplementation(async () => ok(page(items.map(item => ({...item})))) as never);
    jest.spyOn(target.repositories.reminders, 'setEnabled').mockImplementation(async (id, enabled) => {
      items = items.map(item => (item.id === id ? {...item, enabledIntent: enabled, nextOccurrence: null} : item));
      return ok({}) as never;
    });
  });

  // Coming back to Home refreshes `now`; no wording changed, so no row should
  // render. The "Next" card is not a row and may.
  expect(await rendersDuring(() => act(() => mockRefocus()))).toBeLessThanOrEqual(1);

  const toggles = screen.getAllByRole('switch');
  const renders = await rendersDuring(() => fireEvent(toggles[4]!, 'valueChange', false));
  expect(container.repositories.reminders.setEnabled).toHaveBeenCalledTimes(1);
  // The switched row, plus the "Next" card above the list.
  expect(renders).toBeLessThanOrEqual(2);
  teardown();
});
