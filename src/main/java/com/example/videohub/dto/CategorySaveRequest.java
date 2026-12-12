package com.example.videohub.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record CategorySaveRequest(
        @NotNull @Min(0) Long parentId,
        @NotBlank @Size(max = 100) String name,
        @NotNull Integer sort,
        @NotNull Integer status) {
}
