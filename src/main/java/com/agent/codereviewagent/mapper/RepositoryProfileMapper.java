package com.agent.codereviewagent.mapper;

import com.agent.codereviewagent.models.entity.RepositoryProfileEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

/** 工作台仓库配置表。 */
@Mapper
public interface RepositoryProfileMapper extends BaseMapper<RepositoryProfileEntity> {
    /** 两个管理员同时登记同一平台身份时，只创建一次。 */
    @Insert("""
            INSERT INTO repository_profile(platform,remote_id,full_name,url,standard_paths,spec_paths,review_prompt,webhook_secret)
            VALUES(#{platform},#{remoteId},#{fullName},#{url},#{standardPaths},#{specPaths},#{reviewPrompt},#{webhookSecret})
            ON CONFLICT DO NOTHING
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int register(RepositoryProfileEntity entity);

    /** 修改文档路径与审查规则 Prompt，不覆盖已有的 webhook_secret。 */
    @Update("""
            UPDATE repository_profile
            SET standard_paths = #{standardPaths},
                spec_paths = #{specPaths},
                review_prompt = #{reviewPrompt}
            WHERE id = #{id}
            """)
    int updateSettings(@Param("id") long id,
                       @Param("standardPaths") String standardPaths,
                       @Param("specPaths") String specPaths,
                       @Param("reviewPrompt") String reviewPrompt);

    /** 仅轮换指定 GitLab 仓库的独立 Webhook 密钥。 */
    @Update("""
            UPDATE repository_profile
            SET webhook_secret = #{webhookSecret}
            WHERE id = #{id} AND platform = 'gitlab'
            """)
    int updateWebhookSecret(@Param("id") long id, @Param("webhookSecret") String webhookSecret);
}
