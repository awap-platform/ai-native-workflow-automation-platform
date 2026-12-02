import { fireEvent, screen } from "@testing-library/react";

import OrgTreeNode from "../OrgTreeNode";
import { expectNoA11yViolations } from "../../../test-utils/a11y";
import { renderWithI18n } from "../../../test-utils/i18n";

const companies = [
  {
    id: "company-1",
    name: "Acme",
    departments: [
      {
        id: "dept-1",
        name: "Engineering",
        teams: [
          {
            id: "team-1",
            name: "Platform",
            users: [{ id: "user-1", fullName: "Ada Lovelace", email: "ada@example.com" }],
          },
        ],
      },
    ],
  },
];

describe("OrgTreeNode", () => {
  it("expands company, department and team levels", () => {
    renderWithI18n(<OrgTreeNode companies={companies} />);

    expect(screen.getByRole("button", { name: /acme/i })).toHaveAttribute(
      "aria-expanded",
      "false",
    );
    fireEvent.click(screen.getByRole("button", { name: /acme/i }));
    fireEvent.click(screen.getByRole("button", { name: /engineering/i }));
    fireEvent.click(screen.getByRole("button", { name: /platform/i }));

    expect(screen.getByText(/ada lovelace/i)).toBeInTheDocument();
  });

  it("collapses an expanded node", () => {
    renderWithI18n(<OrgTreeNode companies={companies} />);
    const company = screen.getByRole("button", { name: /acme/i });
    fireEvent.click(company);
    expect(company).toHaveAttribute("aria-expanded", "true");
    fireEvent.click(company);
    expect(company).toHaveAttribute("aria-expanded", "false");
  });

  it("has no accessibility violations", async () => {
    const { container } = renderWithI18n(<OrgTreeNode companies={companies} />);
    await expectNoA11yViolations(container);
  });
});
