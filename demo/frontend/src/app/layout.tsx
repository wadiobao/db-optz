import type { Metadata } from "next";
import { Inter, JetBrains_Mono } from "next/font/google";
import "./globals.css";

const inter = Inter({
  subsets: ["latin", "vietnamese"],
  variable: "--font-sans",
  display: "swap",
});

const jetbrainsMono = JetBrains_Mono({
  subsets: ["latin"],
  variable: "--font-mono",
  display: "swap",
});

export const metadata: Metadata = {
  title: "sql-optz Workbench — Hibernate, JPA, Native SQL & JDBC Inspector",
  description:
    "Live PostgreSQL 16 + Spring Boot 3 workbench demonstrating how sql-optz intercepts Hibernate, Spring Data JPA, Native SQL, and raw JDBC against live schema metadata and YAML policy.",
};

/**
 * Root layout for the sql-optz engineering workbench.
 */
export default function RootLayout({
  children,
}: Readonly<{
  children: React.ReactNode;
}>) {
  return (
    <html lang="en" className={`${inter.variable} ${jetbrainsMono.variable}`}>
      <body className="bg-white font-sans text-[#0F172A] antialiased selection:bg-[#1D4ED8]/15 selection:text-[#0F172A]">
        {children}
      </body>
    </html>
  );
}
