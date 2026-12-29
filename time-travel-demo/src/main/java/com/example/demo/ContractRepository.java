package com.example.demo;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

/** JPA / Hibernate access. */
public interface ContractRepository extends JpaRepository<Contract, Long> {

    @Query("select count(c) from Contract c where c.expiryDate < current_date")
    long countExpiredJpql();

    @Query(value = "select count(*) from contract where expiry_date < now()", nativeQuery = true)
    long countExpiredNative();
}
