import { render, screen } from "@testing-library/react";

import { AnalyticsChart } from "../AnalyticsChart";
import { expectNoA11yViolations } from "../../../test-utils/a11y";

describe("AnalyticsChart", () => {
  it("renders an empty state when there are no buckets", () => {
    render(<AnalyticsChart buckets={[]} />);
    expect(screen.getByText(/no buckets/i)).toBeInTheDocument();
  });

  it("exposes every value through the labelled image and the bucket labels", () => {
    render(
      <AnalyticsChart
        buckets={[
          { bucket: "2026-11-20", total: 4 },
          { bucket: "2026-11-21", total: 8 },
        ]}
      />,
    );

    expect(screen.getByRole("img")).toHaveAccessibleName(
      "Event totals by bucket. 2026-11-20: 4, 2026-11-21: 8",
    );
    expect(screen.getByText("2026-11-21")).toBeInTheDocument();
  });

  it("has no accessibility violations", async () => {
    const { container } = render(
      <AnalyticsChart buckets={[{ bucket: "2026-11-20", total: 3 }]} />,
    );
    await expectNoA11yViolations(container);
  });
});
