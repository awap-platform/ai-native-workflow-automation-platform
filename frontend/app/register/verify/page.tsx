import { Suspense } from "react";
import AuthShell from "../../../components/layout/AuthShell";
import VerifySignupCard from "../../../components/auth/VerifySignupCard";

export default function VerifySignupPage() {
  return (
    <AuthShell>
      <Suspense
        fallback={
          <div className="awap-card mx-auto w-full max-w-lg" role="status" aria-live="polite">
            <span className="sr-only">Verifying the workspace…</span>
            <span aria-hidden="true" className="awap-skeleton awap-skeleton-title block" />
            <span aria-hidden="true" className="awap-skeleton awap-skeleton-line block" />
          </div>
        }
      >
        <VerifySignupCard />
      </Suspense>
    </AuthShell>
  );
}
