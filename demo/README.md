# `db-optz` Polyglot Demo (PostgreSQL 16 + MongoDB 7)

Interactive bilingual (VI / EN) workbench showcasing `db-optz` across **Hibernate ORM**, **Spring Data JPA**, **Native SQL**, **Raw JDBC**, and **MongoDB 7**, including live **Runtime Anti-IDOR (`OptzTenantContext`)**, **AI Sandbox**, **ESR & `QUERY_PLANNER` Explain**, and a unified **Control Plane (`/actuator/dboptz`)**.

## Mode 1 (Default — Zero New DB Docker Images!)

Reuse PostgreSQL and MongoDB instances **already running on your machine** (no extra `postgres`/`mongo` images downloaded):

1. Create an empty `fintech_demo` database on your existing PostgreSQL instance once:
   ```sql
   CREATE DATABASE fintech_demo;
   ```
   *(MongoDB creates `fintech_demo` automatically. `DEMO_AUTO_SEED=true` idempotently seeds tables, `@dboptz:*` tags, collections, and ESR indexes on first boot.)*

2. Copy `.env.example` → `.env` and fill in your local DB credentials:
   ```powershell
   cd demo
   Copy-Item .env.example .env
   docker compose up --build
   ```

3. Open `http://localhost:3000`.

## Mode 2 (Self-Contained Isolated DB Containers)

If you do **not** have PostgreSQL or MongoDB installed/running locally, layer `docker-compose.local-db.yml`:

```powershell
cd demo
docker compose -f docker-compose.yml -f docker-compose.local-db.yml up --build
```

Clean up demo containers and temporary volumes afterwards without touching other projects:

```powershell
docker compose -f docker-compose.yml -f docker-compose.local-db.yml down -v
```
