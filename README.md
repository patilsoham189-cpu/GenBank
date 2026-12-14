# GenBank (Apna Bank) - Digital Core Banking Platform

[![Java](https://img.shields.io/badge/Java-21%20LTS-ED8B00?logo=openjdk&logoColor=white)](https://www.oracle.com/java/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.1.0-6DB33F?logo=springboot&logoColor=white)](https://spring.io/projects/spring-boot)
[![FastAPI](https://img.shields.io/badge/FastAPI-0.100%2B-009688?logo=fastapi&logoColor=white)](https://fastapi.tiangolo.com/)
[![Python](https://img.shields.io/badge/Python-3.12%2B-3776AB?logo=python&logoColor=white)](https://www.python.org/)
[![MySQL](https://img.shields.io/badge/MySQL-9.0%20%2F%208.0-4479A1?logo=mysql&logoColor=white)](https://www.mysql.com/)
[![Spring Security](https://img.shields.io/badge/Spring%20Security-6%2B-6DB33F?logo=springsecurity&logoColor=white)](https://spring.io/projects/spring-security)
[![GenBank Automated CI](https://github.com/patilsoham189-cpu/GenBank/actions/workflows/ci.yml/badge.svg)](https://github.com/patilsoham189-cpu/GenBank/actions/workflows/ci.yml)
[![Tests](https://img.shields.io/badge/Tests-49%20Passing-25A162?logo=junit5&logoColor=white)](https://junit.org/junit5/)
[![Live Demo](https://img.shields.io/badge/Live_Demo-Render_Cloud-46E3B7?logo=render&logoColor=black)](https://genbank-portal.onrender.com/)
[![License](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

An enterprise-grade, polyglot Core Banking System (CBS) and Retail Internet Banking platform. Built with **Spring Boot 4 (Java 21)** for core financial ledger transactions and customer management, paired with a dedicated **Python FastAPI** microservice for cryptographic multi-factor authentication (OTP) and e-KYC validation.

> **Live Deployment:** [https://genbank-portal.onrender.com/](https://genbank-portal.onrender.com/) *(Hosted on Render Free Tier + TiDB Cloud Starter + Brevo HTTPS OTP; initial cold wake-up after 15m idle takes ~30–50s).*

---

## Architecture Overview

```mermaid
flowchart TD
    subgraph Client["Presentation Layer"]
        User["Retail Customer Browser"]
        Admin["CBS Officer Terminal"]
    end

    subgraph SpringBoot["Spring Boot Core Banking (Port 8080)"]
        Controller["BankController (Spring MVC)"]
        Security["Spring Security (CSRF + BCrypt)"]
        Service["BankingService (Transactional Core)"]
        JPA["Spring Data JPA / Hibernate"]
    end

    subgraph PythonService["Auth Microservice (Port 8000)"]
        FastAPI["FastAPI OTP Engine"]
        Crypto["Secrets Module (CSPRNG)"]
        RateLimiter["In-Memory Rate Limiter & TTL"]
    end

    subgraph Database["Data Layer (Port 3306)"]
        MySQL[("MySQL 8.0+ / 9.0+ Database\ngenbank_db")]
    end

    User -->|HTTP / Form Submissions| Controller
    Admin -->|CBS Operations & Audit| Controller
    Controller --> Security
    Security --> Service
    Service -->|REST HTTP POST| FastAPI
    FastAPI --> Crypto
    FastAPI --> RateLimiter
    Service --> JPA
    JPA -->|Double-Entry SQL / Optimistic Locking| MySQL
```

---

## Key Engineering Highlights

### 1. Double-Entry Clearing Ledger
- Every fund transfer automatically records dual immutable transactions (**DEBIT** for the remitter, **CREDIT** for the beneficiary) bound by a shared clearing reference ID (`TXN...`).
- Composite unique constraint `(reference_id, account_number)` ensures ledger balance integrity and prevents duplicate clearing execution.

### 2. Optimistic Concurrency Control (`@Version`)
- The customer balance is protected against race conditions and concurrent transfer requests ("Lost Updates") using JPA `@Version` optimistic locking.
- Prevents balance corruption when multiple asynchronous requests target the same account simultaneously.

### 3. Polyglot Microservices Integration
- **Core Platform:** Spring Boot 4 handling transaction orchestration, session security, and database persistence.
- **Authentication Service:** Python FastAPI microservice providing cryptographic OTP generation via `secrets` CSPRNG, TTL-based expiration (5 minutes), brute-force lockout (max 3 attempts), and sliding-window rate limiting.

### 4. Core Banking System (CBS) Terminal
- Real-time live clearing audit log displaying recent bank-wide clearing operations.
- Customer directory search with multi-field filtering (Name, Account Number, Email).
- Administrative account control: immediate freezing and restoring of customer accounts (`ACTIVE`, `FROZEN`, `BLOCKED`).

### 5. Indian Banking Standards Compliance
- RBI-compliant 11-character uniform Indian Financial System Code: `GBIN0GENBNK`.
- Algorithmic unique account number generation with bank prefix (`GB...`).
- Salted BCrypt password encryption (`$2a$10$...`) with automatic legacy credential upgrade on startup.

---

## Tech Stack

| Component | Technology | Description |
| :--- | :--- | :--- |
| **Backend Core** | Java 21 LTS, Spring Boot 4.1.0 | Core banking logic, MVC, REST APIs |
| **Microservice** | Python 3.12+, FastAPI, Uvicorn | Asynchronous OTP dispatch and verification |
| **Database** | MySQL 8.0+ / 9.0+ | Relational persistence with InnoDB engine |
| **ORM** | Hibernate 7, Spring Data JPA | Entity mappings, repository pattern, `@Version` locking |
| **Security** | Spring Security 6, BCrypt | Form-based auth, CSRF tokens, session migration |
| **Frontend** | Thymeleaf, HTML5, CSS3, JavaScript | Modern netbanking UI & CBS dark terminal theme |
| **Testing** | JUnit 5, Mockito, MockMvc, H2, Pytest | Unit, security/CSRF, concurrency, &amp; FastAPI microservice tests |
| **CI/CD & Build** | GitHub Actions, Maven Wrapper (`mvnw`), Docker | Automated test pipeline, Docker Compose, &amp; fat JAR packaging |

---

## Project Structure

```
GenBank/
├── .github/workflows/
│   └── ci.yml                  # GitHub Actions CI (Java 21 + Python 3.12 test pipeline)
├── Auth-Service/               # Python FastAPI Microservice
│   ├── Dockerfile              # Container image for FastAPI OTP service
│   ├── main.py                 # FastAPI OTP endpoints, async Gmail SMTP pool, rate limiter & TTL
│   ├── test_main.py            # 8 automated pytest endpoint & security tests
│   ├── requirements.txt        # Python microservice runtime dependencies
│   ├── requirements-test.txt   # Pytest & HTTPX automated test dependencies
│   └── latest_otp.txt          # Local terminal OTP output log (gitignored)
├── db/
│   └── schema.sql              # MySQL DDL schema and initial seed data
├── src/
│   ├── main/
│   │   ├── java/com/genbank/apnabank/
│   │   │   ├── config/         # SecurityConfig, BankConstants, DataInitializer
│   │   │   ├── controller/     # BankController (User & CBS Admin endpoints)
│   │   │   ├── dto/            # TransferRequest
│   │   │   ├── model/          # User, Admin, Transaction, AccountStatus
│   │   │   ├── repository/     # UserRepository, AdminRepository, TransactionRepository
│   │   │   ├── service/        # BankingService (Core financial logic)
│   │   │   └── GenBankApplication.java
│   │   └── resources/
│   │       ├── application.properties
│   │       └── templates/      # Thymeleaf UI (index, user_dashboard, admin_dashboard)
│   └── test/
│       ├── java/com/genbank/apnabank/
│       │   ├── BankingServiceTests.java            # Unit tests & edge-case checks
│       │   ├── BankControllerIntegrationTests.java # MockMvc, CSRF, HTML ledger & concurrency tests
│       │   └── GenBankApplicationTests.java        # Spring Boot H2 context integration test
│       └── resources/
│           └── application-test.properties         # Isolated H2 MySQL-mode test database config
├── Dockerfile                  # Container image for Spring Boot core banking platform
├── docker-compose.yml          # Multi-container orchestration (MySQL + FastAPI + Spring Boot)
├── render.yaml                 # Render Free-Tier Blueprint (Spring Boot + FastAPI)
├── run.bat                     # 1-Click accelerated launcher for Windows
├── run.sh                      # 1-Click launcher for Linux / macOS / Docker
├── run-tests.bat               # 1-Click full-stack automated test runner (Pytest + Maven)
├── run-live-smoke-test.bat     # On-demand live stack & SMTP pre-deploy smoke runner
├── smoke_test_live.py          # Cross-service, Gmail SMTP, MySQL & optional inbox smoke verifier
├── stop.bat                    # 1-Click clean shutdown script
├── pom.xml                     # Maven project definition
└── README.md
```

---

## Quickstart Guide

### Prerequisites
- **Java:** JDK 21 or higher ([Eclipse Temurin / OpenJDK](https://adoptium.net/))
- **Python:** Python 3.10+ ([python.org](https://www.python.org/)) with `pip`
- **Database:** MySQL 8.0+ or 9.0+ running on port `3306`

### 1. Database Setup
Ensure MySQL is running, then create the database and seed records using the provided script:
```bash
mysql -u root -p < db/schema.sql
```

### 2. Install Python Dependencies
```bash
cd Auth-Service
pip install -r requirements.txt
cd ..
```

### 3. Launching the Platform

#### Option A: Docker Compose (Universal 1-Click Launch)
Ensure Docker is running, then boot the entire system (MySQL 8.4 + FastAPI Microservice + Spring Boot):
```bash
docker compose up --build
```
*The platform automatically spins up the database, mounts seed records, launches the authentication microservice, and starts the core banking platform on `http://localhost:8080/`.*

#### Option B: One-Click Windows Launcher
Double-click [`run.bat`](run.bat) or run from PowerShell:
```cmd
.\run.bat
```

#### Option C: Linux / macOS Launcher
```bash
chmod +x run.sh
./run.sh
```

#### Option D: Manual Startup
1. **Start the Python OTP Microservice:**
   ```bash
   cd Auth-Service
   python main.py
   ```
2. **Start the Spring Boot Platform:**
   ```bash
   ./mvnw spring-boot:run
   ```
3. Open your browser and navigate to: `http://localhost:8080/`

---

## Getting Started (Registration & Administration)

- **Customer Onboarding:** Open the **Register Account** tab, fill in applicant details, click **Send 6-Digit Verification Code**, and verify using the emailed OTP (or console demo fallback when `SMTP_USER` / `SMTP_PASSWORD` are unset). Each newly registered account starts with `₹1,000.00` activation balance and an initial `CREDIT` ledger entry.
- **CBS Administrator Terminal:** Access the **CBS Admin** tab using the administrator email provisioned in the `admins` table via [DataInitializer.java](src/main/java/com/genbank/apnabank/config/DataInitializer.java). Admin login enforces strict email-only authentication and a single master administrator account.

---

## Running Automated Tests

The project ships with **49 automated tests** (41 Java tests running on an isolated in-memory H2 MySQL-mode database + 8 Python FastAPI `pytest` tests) plus CI automation via GitHub Actions:

### 1. Run the Full Automated Suite
On Windows (runs both FastAPI `pytest` and Maven `test`):
```cmd
.\run-tests.bat
```
Or run manually per service:
```bash
# Spring Boot Unit, Security/CSRF, MockMvc HTML & Concurrency Tests (41 tests)
./mvnw test

# Python FastAPI OTP Microservice Tests (8 tests)
cd Auth-Service
pip install -r requirements-test.txt
pytest -v
```

### 2. Run the Live Pre-Deploy Smoke Test (Optional)
With MySQL, FastAPI (`8000`), and Spring Boot (`8080`) running, verify live cross-service connectivity, Gmail SMTP authentication, and real inbox OTP delivery:
```cmd
.\run-live-smoke-test.bat
# Or verify a real inbox OTP delivery + signup round-trip:
.\run-live-smoke-test.bat --email your.email@example.com
```

All tests validate:
- Account registration, Bean Validation (`@Pattern` mobile format), OTP verification, and duplicate checks
- BCrypt password encryption, CSRF protection, role isolation, and strict email-only CBS admin login
- Double-entry ledger generation, HTML passbook balance reflection, and concurrent transfer race safety (`@Version`)
- Frozen/blocked account transaction prevention & insufficient funds handling
- FastAPI OTP CSPRNG generation, rate limiting (`429`), brute-force attempt lockout, and 5-minute TTL expiration

---

## License
This project is open-source and available under the [MIT License](LICENSE).
