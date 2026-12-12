package com.example.videohub.service;

import com.example.videohub.config.CategoryCacheProperties;
import com.example.videohub.dto.CategoryNode;
import com.example.videohub.entity.Category;
import com.example.videohub.mapper.CategoryMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CategoryServiceTest {
    @Mock private CategoryMapper categoryMapper;
    @Mock private StringRedisTemplate redisTemplate;

    @Test
    void oneQueryBuildsOrderedThreeLevelTree() {
        when(categoryMapper.selectList(any())).thenReturn(List.of(
                category(1, 0, "科技", 1, 20),
                category(2, 1, "数码", 2, 10),
                category(3, 2, "手机", 3, 10),
                category(4, 0, "影视", 1, 10)));
        CategoryService service = new CategoryService(categoryMapper, redisTemplate,
                new ObjectMapper(), new CategoryCacheProperties(6, 30));

        List<CategoryNode> tree = service.buildTreeOneQuery();

        assertThat(tree).extracting(CategoryNode::getName).containsExactly("影视", "科技");
        assertThat(tree.get(1).getChildren().get(0).getName()).isEqualTo("数码");
        assertThat(tree.get(1).getChildren().get(0).getChildren().get(0).getName()).isEqualTo("手机");
    }

    private Category category(long id, long parentId, String name, int level, int sort) {
        Category category = new Category();
        category.setId(id); category.setParentId(parentId); category.setName(name);
        category.setLevel(level); category.setSort(sort); category.setStatus(1);
        return category;
    }
}
