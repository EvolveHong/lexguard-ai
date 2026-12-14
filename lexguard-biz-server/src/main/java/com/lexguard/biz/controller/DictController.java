package com.lexguard.biz.controller;

import com.lexguard.biz.infrastructure.entity.TypoDictEntity;
import com.lexguard.biz.service.TypoDictService;
import com.lexguard.common.api.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/dict")
@RequiredArgsConstructor
public class DictController {

    private final TypoDictService typoDictService;

    @GetMapping("/typo")
    public ApiResponse<List<TypoDictEntity>> listTypos() {
        return ApiResponse.ok(typoDictService.listAll());
    }

    @PostMapping("/typo")
    public ApiResponse<TypoDictEntity> addTypo(@RequestBody TypoDictEntity entity) {
        return ApiResponse.ok(typoDictService.add(entity));
    }

    @DeleteMapping("/typo/{id}")
    public ApiResponse<Void> deleteTypo(@PathVariable Long id) {
        typoDictService.delete(id);
        return ApiResponse.ok();
    }
}
