# LedgerFlow
“A payments and ledger backend I’m building to learn how money systems stay correct.”

## Prerequisites
- Java 21+
- Docker (for Testcontainers integration tests)
- PostgreSQL 15+ with a `ledgerflow` database (for running the app locally)

## Running Locally

### PowerShell (Windows)
```powershell
cd LedgerFlow
$env:SPRING_PROFILES_ACTIVE="dev"
$env:DB_PASSWORD="your-password"
.\mvnw.cmd spring-boot:run
