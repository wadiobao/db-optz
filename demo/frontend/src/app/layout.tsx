import type { Metadata } from "next";
import "./globals.css";

export const metadata: Metadata = {
  title: "sql-optz — Live SQL Guard, Lint & Fintech Console",
  description:
    "Interactive PostgreSQL + Spring Boot demo showcasing fail-closed SQL guards, lints, safe SQL rewriter, async EXPLAIN, and Micrometer telemetry.",
};

/**
 * Root layout for the sql-optz full-stack demo console.
 */
export default function RootLayout({
  children,
}: Readonly<{
  children: React.ReactNode;
}>) {
  return (
    <html lang="en">
      <body className="antialiased selection:bg-emerald-500/30 selection:text-emerald-100">
        {children}
      </body>
    </html>
  );
}
