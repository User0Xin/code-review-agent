package com.agent.codereviewagent.service;

import com.agent.codereviewagent.mapper.RepositoryProfileMapper;
import com.agent.codereviewagent.mapper.RepositorySkillMapper;
import com.agent.codereviewagent.models.dto.RepositoryRequest;
import com.agent.codereviewagent.models.dto.SkillImportRequest;
import com.agent.codereviewagent.models.entity.RepositoryProfileEntity;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.springframework.core.io.ClassPathResource;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.*;
import java.util.stream.Collectors;

/** 管理仓库配置、平台身份和指令。评审开始时生成不可变快照。 */
@Service
public class RepositoryProfiles {
    public static final String GITLAB_WEBHOOK_PATH = "/gitlab/webhooks/merge-requests";
    private static final String INVALID_REVIEW_PROMPT = "审查规则 Prompt 不能包含空字符，且 UTF-8 长度不能超过 64 KiB";
    private static final List<String> SLOTS = List.of("review","false-positive","summary");
    private static final SecureRandom SECRET_RANDOM = new SecureRandom();
    private final RepositoryProfileMapper profiles;
    private final RepositorySkillMapper skills;
    private final RepositoryAccess access;

    public RepositoryProfiles(RepositoryProfileMapper profiles, RepositorySkillMapper skills, RepositoryAccess access) {
        this.profiles = profiles; this.skills = skills; this.access = access;
    }

    /** 生成 32 字节随机数经无填充 URL-safe Base64 编码的 43 位独立 Webhook 密钥。 */
    public static String generateWebhookSecret() {
        byte[] bytes = new byte[32];
        SECRET_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** 归一化审查规则 Prompt：空白归为 ""，换行统一 \n 并去首尾空白，拦截空字符与超过 64 KiB 的文本。 */
    public static String normalizeReviewPrompt(String reviewPrompt) {
        if (reviewPrompt == null) {
            return "";
        }
        if (reviewPrompt.indexOf('\u0000') >= 0) {
            throw new IllegalArgumentException(INVALID_REVIEW_PROMPT);
        }
        String normalized = reviewPrompt.replace("\r\n", "\n").replace("\r", "\n").strip();
        if (normalized.getBytes(StandardCharsets.UTF_8).length > 65536) {
            throw new IllegalArgumentException(INVALID_REVIEW_PROMPT);
        }
        return normalized;
    }

    public List<RepositoryProfile> list() {
        return profiles.selectList(Wrappers.<RepositoryProfileEntity>lambdaQuery()
                .orderByAsc(RepositoryProfileEntity::getId)).stream().map(this::view).toList();
    }
    public Optional<RepositoryProfile> find(String platform, long remoteId) {
        return Optional.ofNullable(profiles.selectOne(Wrappers.<RepositoryProfileEntity>lambdaQuery()
                .eq(RepositoryProfileEntity::getPlatform,platform).eq(RepositoryProfileEntity::getRemoteId,remoteId))).map(this::view);
    }
    public RepositoryProfile get(long id) { return view(entity(id)); }

    public RepositoryProfile create(RepositoryRequest request) {
        if (request == null) { throw new IllegalArgumentException("无效的仓库链接"); }
        var address = access.address(request.url());
        var item = new RepositoryProfileEntity();
        applySettings(item,request);
        item.setPlatform(address.platform()); item.setFullName(address.fullName()); item.setUrl(address.url());
        item.setWebhookSecret("gitlab".equals(address.platform()) ? generateWebhookSecret() : null);
        // 只从受信任的平台 API 确认绑定的数字身份，不从浏览器接收。
        item.setRemoteId(access.resolve(address));
        if (profiles.register(item) != 1) { throw new IllegalArgumentException("该仓库已存在"); }
        return view(item);
    }

    @Transactional
    public RepositoryProfile update(long id, RepositoryRequest request) {
        if (request == null) { throw new IllegalArgumentException("无效的仓库链接"); }
        var item = entity(id);
        var address = access.address(request.url());
        if (!address.url().equalsIgnoreCase(item.getUrl())) { throw new IllegalArgumentException("已登记仓库的身份不能修改"); }
        applySettings(item,request);
        profiles.updateSettings(id, item.getStandardPaths(), item.getSpecPaths(), item.getReviewPrompt());
        return get(id);
    }

    @Transactional
    public RepositoryProfile rotateWebhookSecret(long id) {
        var item = entity(id);
        if (!"gitlab".equals(item.getPlatform())) {
            throw new IllegalArgumentException("仅 GitLab 仓库支持独立 Webhook 密钥");
        }
        String next;
        do {
            next = generateWebhookSecret();
        } while (next.equals(item.getWebhookSecret()));
        profiles.updateWebhookSecret(id, next);
        return get(id);
    }

    private static void applySettings(RepositoryProfileEntity item, RepositoryRequest request) {
        item.setStandardPaths(String.join("\n",ReviewDocuments.validate(request.standardPaths())));
        item.setSpecPaths(String.join("\n",ReviewDocuments.validate(request.specPaths())));
        item.setReviewPrompt(normalizeReviewPrompt(request.reviewPrompt()));
    }

    public RepositoryProfile.Skill skill(long id,String slot) {
        entity(id);
        validateSlot(slot);
        return skills.list(id).stream().filter(s -> s.slot().equals(slot)).findFirst()
                .map(s -> new RepositoryProfile.Skill(slot,true,s.enabled(),s.content()))
                .orElseGet(() -> new RepositoryProfile.Skill(slot,false,false,defaultSkill(slot)));
    }

    @Transactional
    public RepositoryProfile storeSkill(long id,String slot,SkillImportRequest request) {
        entity(id);
        validateSlot(slot);
        var previous = skills.list(id).stream().filter(s -> s.slot().equals(slot)).findFirst();
        String content = request.content();
        if (content == null) {
            content = previous.orElseThrow(() -> new IllegalArgumentException("请先导入 SKILL.md")).content();
        }
        validateSkill(content);
        boolean enabled = request.enabled() != null ? request.enabled() : true;
        skills.store(id,slot,content,enabled);
        return get(id);
    }

    private static void validateSkill(String text) {
        if (text.isBlank() || text.indexOf('\u0000') >= 0 || text.getBytes(StandardCharsets.UTF_8).length > 65536) {
            throw new IllegalArgumentException("指令必须是非空的 UTF-8 Markdown 文本，最大 64 KiB");
        }
    }

    public RepositoryProfile removeSkill(long id,String slot) {
        entity(id); validateSlot(slot); skills.remove(id,slot); return get(id);
    }

    @Transactional(readOnly = true)
    public ReviewPolicy policy(long id) {
        var profile = get(id);
        var overrides = skills.list(id).stream().filter(RepositorySkillMapper.Entry::enabled)
                .collect(Collectors.toUnmodifiableMap(RepositorySkillMapper.Entry::slot, RepositorySkillMapper.Entry::content));
        return new ReviewPolicy(profile, overrides);
    }
    public static String defaultSkill(String slot) {
        validateSlot(slot);
        try { return new ClassPathResource("skills/" + slot + "/SKILL.md").getContentAsString(StandardCharsets.UTF_8); }
        catch (IOException unreadable) { throw new IllegalStateException("内置指令读取失败"); }
    }
    private static void validateSlot(String slot) {
        if (!SLOTS.contains(slot)) { throw new IllegalArgumentException("未知的指令类型"); }
    }
    private RepositoryProfileEntity entity(long id) {
        var entity = profiles.selectById(id);
        if (entity == null) { throw new NoSuchElementException("仓库不存在"); }
        return entity;
    }
    private RepositoryProfile view(RepositoryProfileEntity item) {
        var available = skills.list(item.getId());
        var statuses = SLOTS.stream().map(slot -> available.stream().filter(s -> s.slot().equals(slot)).findFirst()
                .map(s -> new RepositoryProfile.SkillStatus(slot,true,s.enabled()))
                .orElse(new RepositoryProfile.SkillStatus(slot,false,false))).toList();
        boolean gitlab = "gitlab".equals(item.getPlatform());
        String prompt = item.getReviewPrompt() == null ? "" : item.getReviewPrompt();
        return new RepositoryProfile(
                item.getId(),
                item.getPlatform(),
                item.getRemoteId(),
                item.getFullName(),
                item.getUrl(),
                Objects.toString(item.getStandardPaths(), "").lines().toList(),
                Objects.toString(item.getSpecPaths(), "").lines().toList(),
                prompt,
                gitlab ? GITLAB_WEBHOOK_PATH : null,
                gitlab ? item.getWebhookSecret() : null,
                statuses);
    }
}
