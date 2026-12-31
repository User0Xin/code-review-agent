package com.agent.codereviewagent.service;

import java.util.List;

/** 工作台本地编号与平台原生仓库编号独立；旧审查记录沿用其平台命名空间。 */
public record RepositoryProfile(
        long id,
        String platform,
        long remoteId,
        String fullName,
        String url,
        List<String> standardPaths,
        List<String> specPaths,
        String reviewPrompt,
        String webhookPath,
        String webhookSecret,
        List<SkillStatus> skills) {
    public RepositoryProfile(long id, String platform, long remoteId, String fullName, String url,
                             List<String> standardPaths, List<String> specPaths, List<SkillStatus> skills) {
        this(id, platform, remoteId, fullName, url, standardPaths, specPaths, "", null, null, skills);
    }

    public record SkillStatus(String slot, boolean custom, boolean enabled) {}
    public record Skill(String slot, boolean custom, boolean enabled, String content) {}

    public long storageId() { return platform.equals("github") ? -remoteId : remoteId; }

    @Override
    public String toString() {
        return "RepositoryProfile[id=" + id
                + ", platform=" + platform
                + ", remoteId=" + remoteId
                + ", fullName=" + fullName
                + ", url=" + url
                + ", standardPaths=" + standardPaths
                + ", specPaths=" + specPaths
                + ", reviewPromptLength=" + (reviewPrompt == null ? 0 : reviewPrompt.length())
                + ", webhookPath=" + webhookPath
                + ", webhookSecret=" + (webhookSecret == null ? "null" : "[REDACTED]")
                + ", skills=" + skills + "]";
    }
}
