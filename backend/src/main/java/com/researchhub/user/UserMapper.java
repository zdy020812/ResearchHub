package com.researchhub.user;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;

/**
 * MyBatis-Plus 的用户表 Mapper 接口。继承 BaseMapper 后，框架生成常用增删改查实现；具体查询条件由调用它的 Service 构造，接口本身不承担身份校验。
 *
 * 阅读提示：先分清数据结构、工具方法与框架配置的用途，再通过调用位置理解它参与的流程。
 */
@org.apache.ibatis.annotations.Mapper
public interface UserMapper extends BaseMapper<User> {}
