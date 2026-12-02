import { render } from "@testing-library/react";
import type { ReactElement } from "react";

import { LocaleProvider } from "@/lib/locale";
import type { Locale } from "@/lib/i18n";

export function I18nProvider({
  children,
  locale = "en",
}: {
  children: React.ReactNode;
  locale?: Locale;
}) {
  return <LocaleProvider initialLocale={locale}>{children}</LocaleProvider>;
}

/** Render a client component inside the locale provider every component expects. */
export function renderWithI18n(ui: ReactElement, { locale = "en" }: { locale?: Locale } = {}) {
  return render(<I18nProvider locale={locale}>{ui}</I18nProvider>);
}
