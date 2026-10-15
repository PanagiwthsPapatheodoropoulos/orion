package com.orion.ingestion.auth.mapper;

import com.orion.ingestion.auth.entity.UserEntity;
import com.orion.ingestion.auth.dto.UserResponse;
import org.mapstruct.Mapper;

@Mapper(componentModel = "spring")
public interface UserMapper {
    UserResponse toDto(UserEntity entity);
}
