package com.genbank.apnabank.repository;

import com.genbank.apnabank.model.User;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

public interface UserRepository extends JpaRepository<User, Long> {
    Optional<User> findByEmail(String email);
    Optional<User> findByEmailIgnoreCase(String email);
    Optional<User> findByAccountNumber(String accountNumber);
    Optional<User> findByAccountNumberAndIfscCode(String accountNumber, String ifscCode);
    boolean existsByAccountNumber(String accountNumber);
    boolean existsByEmail(String email);
    boolean existsByEmailIgnoreCase(String email);
    boolean existsByPhone(String phone);
    @Query("SELECT COALESCE(SUM(u.balance), 0) FROM User u")
    BigDecimal sumAllBalances();
    List<User> findByFullNameContainingIgnoreCaseOrAccountNumberContainingIgnoreCaseOrEmailContainingIgnoreCase(
            String name, String accountNumber, String email);
}
