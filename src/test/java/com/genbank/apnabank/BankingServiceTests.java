package com.genbank.apnabank;

import com.genbank.apnabank.config.BankConstants;
import com.genbank.apnabank.dto.SignupRequest;
import com.genbank.apnabank.model.*;
import com.genbank.apnabank.repository.AdminRepository;
import com.genbank.apnabank.repository.TransactionRepository;
import com.genbank.apnabank.repository.UserRepository;
import com.genbank.apnabank.service.BankingService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class BankingServiceTests {

    @Mock
    private UserRepository userRepository;

    @Mock
    private AdminRepository adminRepository;

    @Mock
    private TransactionRepository transactionRepository;

    @Mock
    private RestTemplate restTemplate;

    private PasswordEncoder passwordEncoder;
    private BankingService bankingService;

    @BeforeEach
    void setUp() {
        passwordEncoder = new BCryptPasswordEncoder();
        bankingService = new BankingService(userRepository, adminRepository, transactionRepository, passwordEncoder, restTemplate);
    }

    // ---- Registration Tests ----

    @Test
    @DisplayName("registerUser should hash password, generate CSPRNG account number, set initial balance, and create welcome transaction")
    void registerUser_ShouldHashPasswordAndGenerateAccountNumber() {
        User user = new User();
        user.setFullName("Test User");
        user.setEmail("test@example.com");
        user.setPhone("9876543210");
        user.setPassword("Plaintext@123");
        user.setIfscCode("GENB0001234");

        when(userRepository.existsByEmailIgnoreCase("test@example.com")).thenReturn(false);
        when(userRepository.existsByPhone("9876543210")).thenReturn(false);
        when(userRepository.existsByAccountNumber(anyString())).thenReturn(false);
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));

        User result = bankingService.registerUser(user);

        assertNotNull(result.getAccountNumber());
        assertTrue(result.getAccountNumber().startsWith("GB"));
        assertEquals(BankConstants.BANK_IFSC, result.getIfscCode());
        assertEquals(new BigDecimal("1000.00"), result.getBalance());
        assertEquals(AccountStatus.ACTIVE, result.getStatus());
        assertNotEquals("Plaintext@123", result.getPassword());
        assertTrue(passwordEncoder.matches("Plaintext@123", result.getPassword()));

        verify(userRepository).save(user);
        verify(transactionRepository).save(argThat(tx ->
                tx.getType() == TransactionType.CREDIT &&
                tx.getAmount().compareTo(new BigDecimal("1000.00")) == 0 &&
                tx.getNarration().contains("Activation Reward")
        ));
    }

    @Test
    @DisplayName("registerUser should clear attacker-supplied id, version, balance, status, and IFSC (mass assignment defense)")
    void registerUser_ShouldClearTamperedEntityFields() {
        User user = new User();
        user.setId(999L);
        user.setVersion(5L);
        user.setFullName("Test User");
        user.setEmail("TEST@Example.com");
        user.setPhone("9876543210");
        user.setPassword("Plaintext@123");
        user.setIfscCode("EVIL0001234");
        user.setBalance(new BigDecimal("999999.00"));
        user.setStatus(AccountStatus.FROZEN);

        when(userRepository.existsByEmailIgnoreCase("test@example.com")).thenReturn(false);
        when(userRepository.existsByPhone("9876543210")).thenReturn(false);
        when(userRepository.existsByAccountNumber(anyString())).thenReturn(false);
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));

        User result = bankingService.registerUser(user);

        assertNull(result.getId());
        assertNull(result.getVersion());
        assertEquals("test@example.com", result.getEmail());
        assertEquals(BankConstants.BANK_IFSC, result.getIfscCode());
        assertEquals(new BigDecimal("1000.00"), result.getBalance());
        assertEquals(AccountStatus.ACTIVE, result.getStatus());
    }

    @Test
    @DisplayName("registerCustomer should map SignupRequest DTO safely into a new User entity")
    void registerCustomer_FromDto_ShouldSucceed() {
        SignupRequest dto = new SignupRequest();
        dto.setFullName("  Aarav Sharma  ");
        dto.setEmail("  AARAV@Example.com ");
        dto.setPhone(" 9876543210 ");
        dto.setPassword("StrongPass@123");
        dto.setOtp("123456");

        when(userRepository.existsByEmailIgnoreCase("aarav@example.com")).thenReturn(false);
        when(userRepository.existsByPhone("9876543210")).thenReturn(false);
        when(userRepository.existsByAccountNumber(anyString())).thenReturn(false);
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));

        User result = bankingService.registerCustomer(dto);

        assertEquals("Aarav Sharma", result.getFullName());
        assertEquals("aarav@example.com", result.getEmail());
        assertEquals("9876543210", result.getPhone());
        assertEquals(BankConstants.BANK_IFSC, result.getIfscCode());
        assertTrue(passwordEncoder.matches("StrongPass@123", result.getPassword()));
    }

    @Test
    @DisplayName("registerUser should throw generic error when email already exists (anti-enumeration)")
    void registerUser_DuplicateEmail_ShouldThrowException() {
        User user = new User();
        user.setEmail("existing@example.com");
        user.setPhone("9876543210");

        when(userRepository.existsByEmailIgnoreCase("existing@example.com")).thenReturn(true);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> bankingService.registerUser(user));
        assertTrue(ex.getMessage().contains("Unable to complete registration"));
        verify(userRepository, never()).save(any(User.class));
    }

    @Test
    @DisplayName("registerUser should throw generic error when phone already exists (anti-enumeration)")
    void registerUser_DuplicatePhone_ShouldThrowException() {
        User user = new User();
        user.setEmail("new@example.com");
        user.setPhone("9876543210");

        when(userRepository.existsByEmailIgnoreCase("new@example.com")).thenReturn(false);
        when(userRepository.existsByPhone("9876543210")).thenReturn(true);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> bankingService.registerUser(user));
        assertTrue(ex.getMessage().contains("Unable to complete registration"));
        verify(userRepository, never()).save(any(User.class));
    }

    @Test
    @DisplayName("registerUser should retry on duplicate account number")
    void registerUser_ShouldRetryOnDuplicateAccountNumber() {
        User user = new User();
        user.setFullName("Test User");
        user.setEmail("test@example.com");
        user.setPhone("9876543210");
        user.setPassword("StrongPass@123");

        when(userRepository.existsByEmailIgnoreCase(anyString())).thenReturn(false);
        when(userRepository.existsByPhone(anyString())).thenReturn(false);
        when(userRepository.existsByAccountNumber(anyString()))
                .thenReturn(true)
                .thenReturn(false);
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));

        User result = bankingService.registerUser(user);

        assertNotNull(result.getAccountNumber());
        verify(userRepository, atLeast(2)).existsByAccountNumber(anyString());
    }

    // ---- Login Tests ----

    @Test
    @DisplayName("loginUser should succeed with correct BCrypt credentials")
    void loginUser_CorrectCredentials_ShouldSucceed() {
        User user = new User();
        user.setEmail("user@test.com");
        user.setPassword(passwordEncoder.encode("secret"));

        when(userRepository.findByEmailIgnoreCase("user@test.com")).thenReturn(Optional.of(user));

        assertTrue(bankingService.loginUser("user@test.com", "secret").isPresent());
    }

    @Test
    @DisplayName("loginUser should fail with wrong password")
    void loginUser_WrongPassword_ShouldFail() {
        User user = new User();
        user.setEmail("user@test.com");
        user.setPassword(passwordEncoder.encode("secret"));

        when(userRepository.findByEmailIgnoreCase("user@test.com")).thenReturn(Optional.of(user));

        assertTrue(bankingService.loginUser("user@test.com", "wrongpassword").isEmpty());
    }

    @Test
    @DisplayName("loginUser should fail when user not found")
    void loginUser_UserNotFound_ShouldFail() {
        when(userRepository.findByEmailIgnoreCase("unknown@test.com")).thenReturn(Optional.empty());

        assertTrue(bankingService.loginUser("unknown@test.com", "any").isEmpty());
    }

    @Test
    @DisplayName("loginUser should reject legacy plaintext passwords at runtime (BCrypt only)")
    void loginUser_PlainTextPassword_ShouldBeRejected() {
        User user = new User();
        user.setEmail("legacy@test.com");
        user.setPassword("oldplainpassword");

        when(userRepository.findByEmailIgnoreCase("legacy@test.com")).thenReturn(Optional.of(user));

        assertTrue(bankingService.loginUser("legacy@test.com", "oldplainpassword").isEmpty());
        verify(userRepository, never()).save(any(User.class));
    }

    @Test
    @DisplayName("loginUser should reject null inputs, normalize email, and never trim passwords")
    void loginUser_NullAndWhitespaceHandling() {
        assertTrue(bankingService.loginUser(null, "pass").isEmpty());
        assertTrue(bankingService.loginUser("user@test.com", null).isEmpty());
        assertTrue(bankingService.loginUser("user@test.com", "").isEmpty());

        User user = new User();
        user.setEmail("user@test.com");
        user.setPassword(passwordEncoder.encode("secret"));
        when(userRepository.findByEmailIgnoreCase("user@test.com")).thenReturn(Optional.of(user));

        assertTrue(bankingService.loginUser("  USER@test.com  ", "secret").isPresent());
        assertTrue(bankingService.loginUser("user@test.com", "  secret  ").isEmpty());
    }

    @Test
    @DisplayName("loginAdmin should succeed with valid BCrypt email and password")
    void loginAdmin_CorrectCredentials_ShouldSucceed() {
        Admin admin = new Admin();
        admin.setEmail("admin@genbank.com");
        admin.setPassword(passwordEncoder.encode("UniqueRealSecret@2026!"));

        when(adminRepository.findByEmailIgnoreCase("admin@genbank.com")).thenReturn(Optional.of(admin));

        Optional<Admin> result = bankingService.loginAdmin("admin@genbank.com", "UniqueRealSecret@2026!");
        assertTrue(result.isPresent());
        assertEquals("admin@genbank.com", result.get().getEmail());
    }

    @Test
    @DisplayName("loginAdmin should fail with wrong password")
    void loginAdmin_WrongPassword_ShouldFail() {
        Admin admin = new Admin();
        admin.setEmail("admin@genbank.com");
        admin.setPassword(passwordEncoder.encode("UniqueRealSecret@2026!"));

        when(adminRepository.findByEmailIgnoreCase("admin@genbank.com")).thenReturn(Optional.of(admin));

        assertTrue(bankingService.loginAdmin("admin@genbank.com", "WrongPassword").isEmpty());
    }

    @Test
    @DisplayName("loginAdmin should reject hardcoded backdoor passwords (Admin@123 and password123)")
    void loginAdmin_HardcodedBackdoors_ShouldBeRejected() {
        Admin admin = new Admin();
        admin.setEmail("admin@genbank.com");
        admin.setPassword(passwordEncoder.encode("UniqueRealSecret@2026!"));

        when(adminRepository.findByEmailIgnoreCase("admin@genbank.com")).thenReturn(Optional.of(admin));

        assertTrue(bankingService.loginAdmin("admin@genbank.com", "Admin@123").isEmpty());
        assertTrue(bankingService.loginAdmin("admin@genbank.com", "password123").isEmpty());
        verify(adminRepository, never()).save(any(Admin.class));
    }

    @Test
    @DisplayName("loginAdmin should reject legacy plaintext admin passwords at runtime (BCrypt only)")
    void loginAdmin_PlainTextPassword_ShouldBeRejected() {
        Admin admin = new Admin();
        admin.setEmail("admin@genbank.com");
        admin.setPassword("plainAdminPass");

        when(adminRepository.findByEmailIgnoreCase("admin@genbank.com")).thenReturn(Optional.of(admin));

        assertTrue(bankingService.loginAdmin("admin@genbank.com", "plainAdminPass").isEmpty());
        verify(adminRepository, never()).save(any(Admin.class));
    }

    @Test
    @DisplayName("loginAdmin should reject username-only login and accept email only")
    void loginAdmin_EmailOnly_ShouldRejectUsername() {
        when(adminRepository.findByEmailIgnoreCase("admin")).thenReturn(Optional.empty());

        assertTrue(bankingService.loginAdmin("admin", "UniqueRealSecret@2026!").isEmpty());
        assertTrue(bankingService.loginAdmin(null, "UniqueRealSecret@2026!").isEmpty());
        assertTrue(bankingService.loginAdmin("admin@genbank.com", null).isEmpty());
        verify(adminRepository, never()).findByUsernameIgnoreCase(anyString());
    }

    // ---- Transfer Tests ----

    @Test
    @DisplayName("transferMoney should succeed and record both DEBIT and CREDIT ledger transactions")
    void transferMoney_ValidTransfer_ShouldSucceedAndRecordTransactions() {
        User sender = new User();
        sender.setId(1L);
        sender.setFullName("Sender Name");
        sender.setBalance(new BigDecimal("5000.00"));
        sender.setAccountNumber("GB1234567890");
        sender.setStatus(AccountStatus.ACTIVE);

        User beneficiary = new User();
        beneficiary.setId(2L);
        beneficiary.setFullName("Beneficiary Name");
        beneficiary.setBalance(new BigDecimal("1000.00"));
        beneficiary.setAccountNumber("GB9876543210");
        beneficiary.setIfscCode("GBIN0GENBNK");
        beneficiary.setStatus(AccountStatus.ACTIVE);

        when(userRepository.findById(1L)).thenReturn(Optional.of(sender));
        when(userRepository.findByAccountNumberAndIfscCode("GB9876543210", "GBIN0GENBNK"))
                .thenReturn(Optional.of(beneficiary));
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));

        String result = bankingService.transferMoney(1L, "GB9876543210", "GBIN0GENBNK", new BigDecimal("2000.00"));

        assertTrue(result.startsWith("SUCCESS"));
        assertEquals(new BigDecimal("3000.00"), sender.getBalance());
        assertEquals(new BigDecimal("3000.00"), beneficiary.getBalance());
        verify(userRepository, times(2)).save(any(User.class));

        verify(transactionRepository).save(argThat(tx ->
                tx.getType() == TransactionType.DEBIT &&
                Long.valueOf(1L).equals(tx.getUserId()) &&
                tx.getAmount().compareTo(new BigDecimal("2000.00")) == 0
        ));
        verify(transactionRepository).save(argThat(tx ->
                tx.getType() == TransactionType.CREDIT &&
                Long.valueOf(2L).equals(tx.getUserId()) &&
                tx.getAmount().compareTo(new BigDecimal("2000.00")) == 0
        ));
    }

    @Test
    @DisplayName("transferMoney should reject transfer if sender account is FROZEN")
    void transferMoney_FrozenSender_ShouldFail() {
        User sender = new User();
        sender.setId(1L);
        sender.setBalance(new BigDecimal("5000.00"));
        sender.setStatus(AccountStatus.FROZEN);

        when(userRepository.findById(1L)).thenReturn(Optional.of(sender));

        String result = bankingService.transferMoney(1L, "GB9876543210", "GBIN0GENBNK", new BigDecimal("500.00"));

        assertTrue(result.contains("FROZEN"));
        verify(userRepository, never()).save(any(User.class));
        verify(transactionRepository, never()).save(any(Transaction.class));
    }

    @Test
    @DisplayName("transferMoney should reject transfer if beneficiary account is FROZEN")
    void transferMoney_FrozenBeneficiary_ShouldFail() {
        User sender = new User();
        sender.setId(1L);
        sender.setBalance(new BigDecimal("5000.00"));
        sender.setStatus(AccountStatus.ACTIVE);

        User beneficiary = new User();
        beneficiary.setId(2L);
        beneficiary.setStatus(AccountStatus.FROZEN);

        when(userRepository.findById(1L)).thenReturn(Optional.of(sender));
        when(userRepository.findByAccountNumberAndIfscCode("GB9876543210", "GBIN0GENBNK"))
                .thenReturn(Optional.of(beneficiary));

        String result = bankingService.transferMoney(1L, "GB9876543210", "GBIN0GENBNK", new BigDecimal("500.00"));

        assertTrue(result.contains("cannot receive funds"));
        verify(userRepository, never()).save(any(User.class));
    }

    @Test
    @DisplayName("transferMoney should reject BLOCKED sender or beneficiary")
    void transferMoney_BlockedAccounts_ShouldFail() {
        User sender = new User();
        sender.setId(1L);
        sender.setBalance(new BigDecimal("5000.00"));
        sender.setStatus(AccountStatus.BLOCKED);

        when(userRepository.findById(1L)).thenReturn(Optional.of(sender));
        assertTrue(bankingService.transferMoney(1L, "GB9876543210", "GBIN0GENBNK", new BigDecimal("100.00")).contains("BLOCKED"));

        sender.setStatus(AccountStatus.ACTIVE);
        User beneficiary = new User();
        beneficiary.setId(2L);
        beneficiary.setStatus(AccountStatus.BLOCKED);
        when(userRepository.findByAccountNumberAndIfscCode("GB9876543210", "GBIN0GENBNK"))
                .thenReturn(Optional.of(beneficiary));

        assertTrue(bankingService.transferMoney(1L, "GB9876543210", "GBIN0GENBNK", new BigDecimal("100.00")).contains("cannot receive funds"));
    }

    @Test
    @DisplayName("transferMoney should fail with insufficient balance")
    void transferMoney_InsufficientBalance_ShouldFail() {
        User sender = new User();
        sender.setId(1L);
        sender.setBalance(new BigDecimal("100.00"));
        sender.setStatus(AccountStatus.ACTIVE);

        when(userRepository.findById(1L)).thenReturn(Optional.of(sender));

        String result = bankingService.transferMoney(1L, "GB9876543210", "GBIN0GENBNK", new BigDecimal("500.00"));

        assertTrue(result.contains("Insufficient funds"));
        verify(userRepository, never()).save(any(User.class));
    }

    @Test
    @DisplayName("transferMoney should return generic error when beneficiary not found")
    void transferMoney_BeneficiaryNotFound_ShouldFail() {
        User sender = new User();
        sender.setId(1L);
        sender.setBalance(new BigDecimal("5000.00"));
        sender.setStatus(AccountStatus.ACTIVE);

        when(userRepository.findById(1L)).thenReturn(Optional.of(sender));
        when(userRepository.findByAccountNumberAndIfscCode("GB0000000000", "GBIN0GENBNK"))
                .thenReturn(Optional.empty());

        String result = bankingService.transferMoney(1L, "GB0000000000", "GBIN0GENBNK", new BigDecimal("100.00"));

        assertTrue(result.contains("Unable to verify beneficiary details"));
    }

    @Test
    @DisplayName("transferMoney should return generic anti-enumeration error on mismatched IFSC")
    void transferMoney_WrongIfscForExistingAccount_ShouldFailGenerically() {
        User sender = new User();
        sender.setId(1L);
        sender.setBalance(new BigDecimal("5000.00"));
        sender.setStatus(AccountStatus.ACTIVE);

        when(userRepository.findById(1L)).thenReturn(Optional.of(sender));
        when(userRepository.findByAccountNumberAndIfscCode("GB9876543210", "WRONGIFSC"))
                .thenReturn(Optional.empty());

        String result = bankingService.transferMoney(1L, "GB9876543210", "WRONGIFSC", new BigDecimal("100.00"));
        assertTrue(result.contains("Unable to verify beneficiary details"));
        verify(userRepository, never()).findByAccountNumber(anyString());
        verify(transactionRepository, never()).save(any());
    }

    @Test
    @DisplayName("transferMoney should prevent self-transfer")
    void transferMoney_SelfTransfer_ShouldFail() {
        User sender = new User();
        sender.setId(1L);
        sender.setBalance(new BigDecimal("5000.00"));
        sender.setAccountNumber("GB1234567890");
        sender.setIfscCode("GBIN0GENBNK");
        sender.setStatus(AccountStatus.ACTIVE);

        when(userRepository.findById(1L)).thenReturn(Optional.of(sender));
        when(userRepository.findByAccountNumberAndIfscCode("GB1234567890", "GBIN0GENBNK"))
                .thenReturn(Optional.of(sender));

        String result = bankingService.transferMoney(1L, "GB1234567890", "GBIN0GENBNK", new BigDecimal("100.00"));

        assertTrue(result.contains("Cannot transfer funds to your own account"));
    }

    @Test
    @DisplayName("transferMoney should reject null, zero, negative, or below-minimum amounts")
    void transferMoney_InvalidAmounts_ShouldFail() {
        assertTrue(bankingService.transferMoney(1L, "GB1", "GBIN0GENBNK", null).contains("Minimum transfer"));
        assertTrue(bankingService.transferMoney(1L, "GB1", "GBIN0GENBNK", BigDecimal.ZERO).contains("Minimum transfer"));
        assertTrue(bankingService.transferMoney(1L, "GB1", "GBIN0GENBNK", new BigDecimal("-50")).contains("Minimum transfer"));
        assertTrue(bankingService.transferMoney(1L, "GB1", "GBIN0GENBNK", new BigDecimal("0.99")).contains("Minimum transfer"));
        verifyNoInteractions(userRepository, transactionRepository);
    }

    @Test
    @DisplayName("transferMoney should reject fractional-paise and over-limit amounts")
    void transferMoney_PrecisionAndMaxLimit_ShouldFail() {
        assertTrue(bankingService.transferMoney(1L, "GB1", "GBIN0GENBNK", new BigDecimal("10.004")).contains("2 decimal places"));
        assertTrue(bankingService.transferMoney(1L, "GB1", "GBIN0GENBNK", new BigDecimal("100000.01")).contains("Maximum single transfer"));
        verifyNoInteractions(userRepository, transactionRepository);
    }

    @Test
    @DisplayName("transferMoney should allow transferring exact full balance leaving 0.00")
    void transferMoney_ExactBalance_ShouldSucceed() {
        User sender = new User();
        sender.setId(1L);
        sender.setFullName("Sender");
        sender.setAccountNumber("GB1111111111");
        sender.setBalance(new BigDecimal("1000.00"));
        sender.setStatus(AccountStatus.ACTIVE);

        User beneficiary = new User();
        beneficiary.setId(2L);
        beneficiary.setFullName("Receiver");
        beneficiary.setAccountNumber("GB2222222222");
        beneficiary.setIfscCode("GBIN0GENBNK");
        beneficiary.setBalance(new BigDecimal("500.00"));
        beneficiary.setStatus(AccountStatus.ACTIVE);

        when(userRepository.findById(1L)).thenReturn(Optional.of(sender));
        when(userRepository.findByAccountNumberAndIfscCode("GB2222222222", "GBIN0GENBNK"))
                .thenReturn(Optional.of(beneficiary));

        String result = bankingService.transferMoney(1L, "GB2222222222", "GBIN0GENBNK", new BigDecimal("1000.00"));
        assertTrue(result.startsWith("SUCCESS"));
        assertEquals(new BigDecimal("0.00"), sender.getBalance());
        assertEquals(new BigDecimal("1500.00"), beneficiary.getBalance());
    }

    // ---- Admin Teller Credit Tests ----

    @Test
    @DisplayName("adminCreditAccount should credit active customer balance and record CSH CREDIT ledger entry")
    void adminCreditAccount_ValidActiveAccount_ShouldSucceed() {
        User user = new User();
        user.setId(1L);
        user.setFullName("Aarav Sharma");
        user.setAccountNumber("GB1234567890");
        user.setBalance(new BigDecimal("1000.00"));
        user.setStatus(AccountStatus.ACTIVE);

        when(userRepository.findById(1L)).thenReturn(Optional.of(user));
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));

        String result = bankingService.adminCreditAccount(1L, new BigDecimal("500.50"), "Branch Cash Deposit");

        assertTrue(result.startsWith("SUCCESS"));
        assertEquals(new BigDecimal("1500.50"), user.getBalance());
        verify(transactionRepository).save(argThat(tx ->
                tx.getType() == TransactionType.CREDIT &&
                tx.getReferenceId().startsWith("CSH") &&
                "CBS-TELLER".equals(tx.getCounterpartyAccount()) &&
                tx.getAmount().compareTo(new BigDecimal("500.50")) == 0 &&
                tx.getBalanceAfter().compareTo(new BigDecimal("1500.50")) == 0
        ));
    }

    @Test
    @DisplayName("adminCreditAccount should reject invalid, fractional-paise, and over-limit amounts")
    void adminCreditAccount_InvalidAmounts_ShouldThrow() {
        assertThrows(IllegalArgumentException.class,
                () -> bankingService.adminCreditAccount(1L, BigDecimal.ZERO, null));
        assertThrows(IllegalArgumentException.class,
                () -> bankingService.adminCreditAccount(1L, new BigDecimal("10.123"), null));
        assertThrows(IllegalArgumentException.class,
                () -> bankingService.adminCreditAccount(1L, new BigDecimal("100000.01"), null));
        verifyNoInteractions(userRepository, transactionRepository);
    }

    @Test
    @DisplayName("adminCreditAccount should reject FROZEN or missing accounts")
    void adminCreditAccount_FrozenOrMissing_ShouldThrow() {
        User frozen = new User();
        frozen.setId(1L);
        frozen.setStatus(AccountStatus.FROZEN);
        when(userRepository.findById(1L)).thenReturn(Optional.of(frozen));
        assertThrows(IllegalArgumentException.class,
                () -> bankingService.adminCreditAccount(1L, new BigDecimal("100.00"), "Test"));

        when(userRepository.findById(999L)).thenReturn(Optional.empty());
        assertThrows(IllegalArgumentException.class,
                () -> bankingService.adminCreditAccount(999L, new BigDecimal("100.00"), "Test"));
        verify(transactionRepository, never()).save(any());
    }

    // ---- Admin Status Update & Query Tests ----

    @Test
    @DisplayName("updateAccountStatus should change account status")
    void updateAccountStatus_ShouldChangeStatus() {
        User user = new User();
        user.setId(1L);
        user.setStatus(AccountStatus.ACTIVE);

        when(userRepository.findById(1L)).thenReturn(Optional.of(user));

        bankingService.updateAccountStatus(1L, AccountStatus.FROZEN);

        assertEquals(AccountStatus.FROZEN, user.getStatus());
        verify(userRepository).save(user);
    }

    @Test
    @DisplayName("updateAccountStatus should throw IllegalArgumentException when target user does not exist")
    void updateAccountStatus_MissingUser_ShouldThrow() {
        when(userRepository.findById(999L)).thenReturn(Optional.empty());
        assertThrows(IllegalArgumentException.class, () -> bankingService.updateAccountStatus(999L, AccountStatus.FROZEN));
    }

    @Test
    @DisplayName("getTransactionsForAccount should query transactionRepository")
    void getTransactionsForAccount_ShouldReturnList() {
        when(transactionRepository.findByAccountNumberOrderByCreatedAtDesc("GB123"))
                .thenReturn(Collections.emptyList());

        List<Transaction> list = bankingService.getTransactionsForAccount("GB123");
        assertNotNull(list);
        verify(transactionRepository).findByAccountNumberOrderByCreatedAtDesc("GB123");
    }

    @Test
    @DisplayName("searchUsers and getTotalDeposits should use SQL aggregate and handle blank queries")
    void searchUsersAndTotalDeposits_ShouldWorkCorrectly() {
        User u1 = new User();
        when(userRepository.sumAllBalances()).thenReturn(new BigDecimal("2000.00"));
        when(userRepository.findAll()).thenReturn(List.of(u1));

        assertEquals(new BigDecimal("2000.00"), bankingService.getTotalDeposits());
        assertEquals(1, bankingService.searchUsers("   ").size());
        assertEquals(1, bankingService.searchUsers(null).size());

        when(userRepository.findByFullNameContainingIgnoreCaseOrAccountNumberContainingIgnoreCaseOrEmailContainingIgnoreCase(
                "Soham", "Soham", "Soham")).thenReturn(List.of(u1));
        assertEquals(1, bankingService.searchUsers("  Soham ").size());
    }

    // ---- OTP Pipeline Tests ----

    @Test
    @DisplayName("sendOtp should return otp only when explicit demo mode is enabled")
    void sendOtp_ExplicitDemoMode_ShouldReturnOtp() {
        ReflectionTestUtils.setField(bankingService, "otpDemoMode", true);
        when(userRepository.existsByEmailIgnoreCase("new@example.com")).thenReturn(false);
        Map<String, Object> mockResponse = new HashMap<>();
        mockResponse.put("otp", "654321");
        mockResponse.put("email_sent", false);
        mockResponse.put("status", "success");
        when(restTemplate.postForObject(anyString(), any(HttpEntity.class), eq(Map.class)))
                .thenReturn(mockResponse);

        String otp = bankingService.sendOtp("new@example.com");
        assertEquals("654321", otp);
    }

    @Test
    @DisplayName("sendOtpDetailed should never leak OTP by default and should attach X-Internal-API-Key header")
    void sendOtpDetailed_NeverLeaksOtpByDefaultAndSendsApiKey() {
        ReflectionTestUtils.setField(bankingService, "otpDemoMode", false);
        ReflectionTestUtils.setField(bankingService, "otpServiceApiKey", "secret-key");

        when(userRepository.existsByEmailIgnoreCase("new@example.com")).thenReturn(false);
        Map<String, Object> mockResponse = new HashMap<>();
        mockResponse.put("otp", "654321");
        mockResponse.put("email_sent", false);
        when(restTemplate.postForObject(anyString(), any(HttpEntity.class), eq(Map.class)))
                .thenReturn(mockResponse);

        Map<String, Object> result = bankingService.sendOtpDetailed("NEW@example.com");
        assertFalse(result.containsKey("otp"));
        assertEquals(Boolean.FALSE, result.get("demoMode"));
        verify(restTemplate).postForObject(
                anyString(),
                argThat((HttpEntity<?> req) -> "secret-key".equals(req.getHeaders().getFirst("X-Internal-API-Key"))),
                eq(Map.class)
        );
    }

    @Test
    @DisplayName("sendOtp should reject already registered email with generic message")
    void sendOtp_DuplicateEmail_ShouldThrowGenericException() {
        when(userRepository.existsByEmailIgnoreCase("existing@example.com")).thenReturn(true);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> bankingService.sendOtp("existing@example.com"));
        assertTrue(ex.getMessage().contains("If this email is eligible"));
    }

    @Test
    @DisplayName("verifyOtp should return true when microservice succeeds")
    void verifyOtp_Success_ShouldReturnTrue() {
        when(restTemplate.postForObject(anyString(), any(HttpEntity.class), eq(Map.class)))
                .thenReturn(Collections.singletonMap("status", "success"));

        assertTrue(bankingService.verifyOtp("USER@example.com", "123456"));
    }

    @Test
    @DisplayName("verifyOtp should return false when microservice throws exception or OTP is malformed")
    void verifyOtp_Failure_ShouldReturnFalse() {
        assertFalse(bankingService.verifyOtp("user@example.com", "abc"));
        assertFalse(bankingService.verifyOtp("user@example.com", "12345"));
        verifyNoInteractions(restTemplate);

        when(restTemplate.postForObject(anyString(), any(HttpEntity.class), eq(Map.class)))
                .thenThrow(new RestClientException("Invalid OTP"));
        assertFalse(bankingService.verifyOtp("user@example.com", "000000"));
    }

    @Test
    @DisplayName("sendOtpDetailed should throw generic IllegalStateException when microservice is unreachable")
    void sendOtpDetailed_MicroserviceOffline_ShouldThrowIllegalState() {
        when(userRepository.existsByEmailIgnoreCase("new@example.com")).thenReturn(false);
        when(restTemplate.postForObject(anyString(), any(HttpEntity.class), eq(Map.class)))
                .thenThrow(new RestClientException("internal-secret-host connection refused"));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> bankingService.sendOtpDetailed("new@example.com"));
        assertTrue(ex.getMessage().contains("unavailable"));
        assertFalse(ex.getMessage().contains("internal-secret-host"));
    }

    @Test
    @DisplayName("sendOtpDetailed should surface rate-limit (429) and validation (422) errors clearly")
    void sendOtpDetailed_HttpErrorResponses_ShouldNotSayUnavailable() {
        when(userRepository.existsByEmailIgnoreCase("new@example.com")).thenReturn(false);

        when(restTemplate.postForObject(anyString(), any(HttpEntity.class), eq(Map.class)))
                .thenThrow(HttpClientErrorException.create(HttpStatus.TOO_MANY_REQUESTS, "Too Many Requests", null, null, null));
        IllegalArgumentException rateEx = assertThrows(IllegalArgumentException.class,
                () -> bankingService.sendOtpDetailed("new@example.com"));
        assertTrue(rateEx.getMessage().contains("Too many OTP requests"));

        when(restTemplate.postForObject(anyString(), any(HttpEntity.class), eq(Map.class)))
                .thenThrow(HttpClientErrorException.create(HttpStatusCode.valueOf(422), "Unprocessable Content", null, null, null));
        IllegalArgumentException valEx = assertThrows(IllegalArgumentException.class,
                () -> bankingService.sendOtpDetailed("new@example.com"));
        assertTrue(valEx.getMessage().contains("valid email address"));
    }

    @Test
    @DisplayName("sendOtpDetailed should preserve emailSent flag without exposing OTP")
    void sendOtpDetailed_EmailSentTrue_ShouldReturnMetadata() {
        ReflectionTestUtils.setField(bankingService, "otpDemoMode", false);
        when(userRepository.existsByEmailIgnoreCase("new@example.com")).thenReturn(false);
        Map<String, Object> mockResponse = new HashMap<>();
        mockResponse.put("otp", "112233");
        mockResponse.put("email_sent", true);
        mockResponse.put("message", "Email dispatched");
        when(restTemplate.postForObject(anyString(), any(HttpEntity.class), eq(Map.class))).thenReturn(mockResponse);

        Map<String, Object> result = bankingService.sendOtpDetailed("new@example.com");
        assertEquals(Boolean.TRUE, result.get("emailSent"));
        assertFalse(result.containsKey("otp"));
    }
}
