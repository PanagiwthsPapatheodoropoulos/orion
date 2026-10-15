package com.orion.ingestion.audit.mapper;

import com.orion.ingestion.audit.dto.AuditLogDto;
import com.orion.ingestion.audit.entity.AuditLogEntity;
import org.mapstruct.Mapper;

@Mapper(componentModel = "spring")
public interface AuditLogMapper {
    AuditLogDto toDto(AuditLogEntity entity);
}
