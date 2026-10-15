package com.orion.ingestion.threshold.mapper;

import com.orion.ingestion.config.ServiceThresholds;
import com.orion.ingestion.threshold.dto.ThresholdDto;
import com.orion.ingestion.threshold.entity.ThresholdEntity;
import org.mapstruct.BeanMapping;
import org.mapstruct.Mapper;
import org.mapstruct.Mapping;
import org.mapstruct.NullValuePropertyMappingStrategy;

@Mapper(componentModel = "spring")
public interface ThresholdMapper {

    ServiceThresholds toDto(ThresholdEntity entity);

    @BeanMapping(nullValuePropertyMappingStrategy = NullValuePropertyMappingStrategy.IGNORE)
    @Mapping(target = "serviceName", ignore = true)
    @Mapping(target = "updatedAt", ignore = true)
    ThresholdEntity toEntityBase(ServiceThresholds dto);

    default ThresholdEntity toEntity(ServiceThresholds dto, String serviceName) {
        ThresholdEntity entity = toEntityBase(dto);
        entity.setServiceName(serviceName);
        return entity;
    }

    ThresholdDto toApiDto(ThresholdEntity entity);
}
