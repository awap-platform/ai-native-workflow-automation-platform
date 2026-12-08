This is a [Next.js](https://nextjs.org) project bootstrapped with [`create-next-app`](https://nextjs.org/docs/app/api-reference/cli/create-next-app).

## Getting Started

First, run the development server:

```bash
npm run dev
# or
yarn dev
# or
pnpm dev
# or
bun dev
```

Open [http://localhost:3000](http://localhost:3000) with your browser to see the result.

You can start editing the page by modifying `app/page.tsx`. The page auto-updates as you edit the file.

This project uses [`next/font`](https://nextjs.org/docs/app/building-your-application/optimizing/fonts) to automatically optimize and load [Geist](https://vercel.com/font), a new font family for Vercel.

## File size budget

TypeScript/TSX files are capped at 400 non-blank, non-comment lines. A new oversized file fails
CI; an entry in [`scripts/file-size-baseline.json`](../scripts/file-size-baseline.json) may only
shrink and names the refactor work package that owns it. Run
`node scripts/check-file-size.mjs --check` from the repository root.

## API client logging

`lib/api/client.ts` never prints an API call in a production build. In development (or with
`NEXT_PUBLIC_API_DEBUG=1`) it prints one `[api] <method> <path> -> <status> (<ms>)` line;
production emits one redacted event through `lib/monitoring.ts` instead, dispatched as the
`awap:api-telemetry` DOM event. The event carries `route`, `status`, `durationMs` and
`correlationId` only. Failed and slow (>= 1 s) calls are always reported, successful calls are
sampled at 1%.

`lib/**` is closed to `console.*` (except `lib/monitoring.ts`) and `app/`/`components/` may only
use `console.warn`, `console.error` and `console.info`; ESLint and
`pnpm lint:console` both enforce it.

## Learn More

To learn more about Next.js, take a look at the following resources:

- [Next.js Documentation](https://nextjs.org/docs) - learn about Next.js features and API.
- [Learn Next.js](https://nextjs.org/learn) - an interactive Next.js tutorial.

You can check out [the Next.js GitHub repository](https://github.com/vercel/next.js) - your feedback and contributions are welcome!

## Deploy on Vercel

The easiest way to deploy your Next.js app is to use the [Vercel Platform](https://vercel.com/new?utm_medium=default-template&filter=next.js&utm_source=create-next-app&utm_campaign=create-next-app-readme) from the creators of Next.js.

Check out our [Next.js deployment documentation](https://nextjs.org/docs/app/building-your-application/deploying) for more details.
