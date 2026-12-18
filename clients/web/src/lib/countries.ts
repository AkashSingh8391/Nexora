import countries from 'i18n-iso-countries';
import en from 'i18n-iso-countries/langs/en.json';

countries.registerLocale(en);

export const countryList = Object.entries(countries.getNames('en')).sort(
  (a, b) => a[1].localeCompare(b[1]),
);
