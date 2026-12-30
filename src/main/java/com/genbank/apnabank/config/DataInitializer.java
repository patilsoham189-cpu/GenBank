package com.genbank.apnabank.config;

import com.genbank.apnabank.model.Admin;
import com.genbank.apnabank.model.Transaction;
import com.genbank.apnabank.model.TransactionType;
import com.genbank.apnabank.model.User;
import com.genbank.apnabank.repository.AdminRepository;
import com.genbank.apnabank.repository.TransactionRepository;
import com.genbank.apnabank.repository.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;

@Component
public class DataInitializer implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(DataInitializer.class);

    private final AdminRepository adminRepository;
    private final UserRepository userRepository;
    private final TransactionRepository transactionRepository;
    private final PasswordEncoder passwordEncoder;

    @Value("${genbank.admin.email:}")
    private String configuredAdminEmail;

    @Value("${genbank.admin.initial-password:}")
    private String configuredAdminPassword;

    public DataInitializer(AdminRepository adminRepository,
                           UserRepository userRepository,
                           TransactionRepository transactionRepository,
                           PasswordEncoder passwordEncoder) {
        this.adminRepository = adminRepository;
        this.userRepository = userRepository;
        this.transactionRepository = transactionRepository;
        this.passwordEncoder = passwordEncoder;
    }

    @Override
    public void run(String... args) {
        // Seed initial master admin ONLY from environment configuration (no hardcoded passwords)
        List<Admin> allAdmins = adminRepository.findAll();
        if (allAdmins.isEmpty()) {
            if (configuredAdminEmail != null && !configuredAdminEmail.isBlank()
                    && configuredAdminPassword != null && !configuredAdminPassword.isBlank()) {
                Admin admin = new Admin();
                admin.setUsername("admin");
                admin.setEmail(configuredAdminEmail.trim().toLowerCase(Locale.ROOT));
                admin.setPassword(passwordEncoder.encode(configuredAdminPassword));
                adminRepository.save(admin);
                log.info("Initialized single master administrator account from environment configuration.");
            } else {
                log.warn("No admin account exists and ADMIN_EMAIL / ADMIN_INITIAL_PASSWORD are not set. Admin login will be unavailable until configured.");
            }
        } else {
            // Upgrade legacy non-BCrypt admin password hash if present without altering username/email
            Admin primary = allAdmins.get(0);
            if (primary.getPassword() != null && !primary.getPassword().startsWith("$2")) {
                primary.setPassword(passwordEncoder.encode(primary.getPassword()));
                adminRepository.save(primary);
            }
            // Ensure there is strictly one master admin
            for (int i = 1; i < allAdmins.size(); i++) {
                adminRepository.delete(allAdmins.get(i));
            }
        }

        // Standardize existing customer records
        List<User> users = userRepository.findAll();
        for (User user : users) {
            boolean modified = false;

            // Upgrade legacy plain text passwords to BCrypt on startup
            if (user.getPassword() != null && !user.getPassword().startsWith("$2")) {
                user.setPassword(passwordEncoder.encode(user.getPassword()));
                modified = true;
            }

            // Standardize IFSC code if missing or legacy
            if (user.getIfscCode() == null || "GB0001234".equalsIgnoreCase(user.getIfscCode())) {
                user.setIfscCode(BankConstants.BANK_IFSC);
                modified = true;
            }

            // Normalize email to lowercase
            if (user.getEmail() != null) {
                String normalized = user.getEmail().trim().toLowerCase(Locale.ROOT);
                if (!normalized.equals(user.getEmail())) {
                    user.setEmail(normalized);
                    modified = true;
                }
            }

            if (modified) {
                userRepository.save(user);
            }

            // Ensure ledger integrity: if a customer has zero transactions, record an opening balance entry
            List<Transaction> userTxs = transactionRepository.findByAccountNumberOrderByCreatedAtDesc(user.getAccountNumber());
            if (userTxs.isEmpty() && user.getBalance() != null && user.getBalance().compareTo(BigDecimal.ZERO) > 0) {
                Transaction openingTx = new Transaction(
                        user.getId(),
                        "REW" + System.currentTimeMillis() + user.getId(),
                        user.getAccountNumber(),
                        "SYSTEM",
                        "GenBank Digital Onboarding",
                        TransactionType.CREDIT,
                        user.getBalance(),
                        user.getBalance(),
                        "Initial Digital Account Activation Reward"
                );
                transactionRepository.save(openingTx);
                log.info("Reconciled opening ledger entry for account {}", user.getAccountNumber());
            }
        }
    }
}
