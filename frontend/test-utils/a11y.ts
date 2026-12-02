import { axe } from "jest-axe";

/** Assert that the rendered container has no axe-core accessibility violations. */
export async function expectNoA11yViolations(container: HTMLElement): Promise<void> {
  const results = await axe(container, {
    // Third-party shadcn/base-ui primitives are exercised elsewhere; scope the component contract.
    rules: {
      "color-contrast": { enabled: false },
    },
  });
  expect(results).toHaveNoViolations();
}
