-- ======================================================================
-- GenBank (Apna Bank) - MySQL Schema Script
-- Compatible with MySQL 8.0+ / 9.0+
-- NOTE: Provision the initial admin account via ADMIN_EMAIL and
--       ADMIN_INITIAL_PASSWORD environment variables (never hardcode
--       credentials or password hashes in SQL files).
-- ======================================================================

CREATE DATABASE IF NOT EXISTS genbank_db CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
USE genbank_db;

-- 1. Admins Table
CREATE TABLE IF NOT EXISTS admins (
    id BIGINT NOT NULL AUTO_INCREMENT,
    username VARCHAR(255) NOT NULL,
    email VARCHAR(150) NOT NULL,
    password VARCHAR(255) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_admin_username (username),
    UNIQUE KEY uk_admin_email (email)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 2. Retail Customer Accounts Table
CREATE TABLE IF NOT EXISTS users (
    id BIGINT NOT NULL AUTO_INCREMENT,
    account_number VARCHAR(255) NOT NULL,
    ifsc_code VARCHAR(255) NOT NULL,
    full_name VARCHAR(100) NOT NULL,
    email VARCHAR(150) NOT NULL,
    phone VARCHAR(20) NOT NULL,
    password VARCHAR(255) NOT NULL,
    balance DECIMAL(38,2) NOT NULL DEFAULT 0.00,
    created_at TIMESTAMP NULL DEFAULT CURRENT_TIMESTAMP,
    status ENUM('ACTIVE','BLOCKED','FROZEN') NOT NULL DEFAULT 'ACTIVE',
    version BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    UNIQUE KEY uk_user_account (account_number),
    UNIQUE KEY uk_user_email (email),
    UNIQUE KEY uk_user_phone (phone)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 3. Core Clearing Ledger Transactions Table
CREATE TABLE IF NOT EXISTS transactions (
    id BIGINT NOT NULL AUTO_INCREMENT,
    user_id BIGINT DEFAULT NULL,
    reference_id VARCHAR(255) NOT NULL,
    account_number VARCHAR(255) NOT NULL,
    counterparty_account VARCHAR(255) DEFAULT NULL,
    counterparty_name VARCHAR(255) DEFAULT NULL,
    type VARCHAR(20) NOT NULL,
    amount DECIMAL(38,2) NOT NULL,
    balance_after DECIMAL(38,2) NOT NULL,
    narration VARCHAR(255) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    KEY idx_tx_account (account_number),
    KEY idx_tx_created (created_at),
    KEY idx_tx_user (user_id),
    UNIQUE KEY uk_tx_ref_account (reference_id, account_number),
    CONSTRAINT fk_tx_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE SET NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
