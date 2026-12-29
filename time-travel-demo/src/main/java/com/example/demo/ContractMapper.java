package com.example.demo;

import java.time.LocalDate;
import java.time.LocalDateTime;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** MyBatis access. */
@Mapper
public interface ContractMapper {

    @Select("select count(*) from contract where expiry_date < current_date")
    long countExpired();

    @Select("select count(*) from contract where expiry_date < current_date and code like #{prefix} || '%'")
    long countExpiredWithPrefix(@Param("prefix") String prefix);

    @Select("select localtimestamp")
    LocalDateTime databaseLocalTimestamp();

    @Select("select current_date")
    LocalDate databaseCurrentDate();
}
