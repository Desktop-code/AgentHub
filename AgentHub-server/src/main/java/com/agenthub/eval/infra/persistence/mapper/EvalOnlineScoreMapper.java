package com.agenthub.eval.infra.persistence.mapper;

import com.agenthub.eval.infra.persistence.entity.EvalOnlineScoreEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/**
 * eval_online_score 映射。所属域：eval 的 infra。无自定义 XML。
 */
@Mapper
public interface EvalOnlineScoreMapper extends BaseMapper<EvalOnlineScoreEntity> {
}
