/**
 * Shared `Intl` formatters.
 *
 * Constructing an `Intl` object is by far the expensive part in Hermes: 200
 * rows cost 46-122 ms building a formatter per row and about 1-2 ms reusing
 * one (DL-121). Always format dates through here rather than `new Intl...` in
 * a render path.
 *
 * A formatter captures the device's locale and time zone when it is built, so
 * the cache is dropped whenever the app returns to the foreground (where a
 * change made in Settings is picked up) and when the UTC offset moves while
 * the app is open.
 */
import {AppState} from 'react-native';

let dateFormats = new Map<string, Intl.DateTimeFormat>();
let collator: Intl.Collator | null = null;
let offsetWhenBuilt = new Date().getTimezoneOffset();

export const clearIntlCache = (): void => {
  dateFormats = new Map();
  collator = null;
};

AppState.addEventListener('change', state => {
  if (state === 'active') {
    clearIntlCache();
  }
});

/** A reusable `Intl.DateTimeFormat`. `null`/`undefined` means the device's locale. */
export const dateTimeFormat = (
  languageTag: string | null | undefined,
  options: Intl.DateTimeFormatOptions,
): Intl.DateTimeFormat => {
  const offset = new Date().getTimezoneOffset();
  if (offset !== offsetWhenBuilt) {
    offsetWhenBuilt = offset;
    clearIntlCache();
  }
  const key = `${languageTag ?? ''}|${JSON.stringify(options)}`;
  let format = dateFormats.get(key);
  if (!format) {
    format = new Intl.DateTimeFormat(languageTag ?? undefined, options);
    dateFormats.set(key, format);
  }
  return format;
};

/** Same order as `a.localeCompare(b)`, without building a collator per comparison. */
export const compareText = (a: string, b: string): number => {
  collator ??= new Intl.Collator();
  return collator.compare(a, b);
};
