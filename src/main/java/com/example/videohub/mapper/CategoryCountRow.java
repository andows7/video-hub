package com.example.videohub.mapper;

public class CategoryCountRow {
    private Long categoryId;
    private String categoryName;
    private Long count;

    public Long getCategoryId() { return categoryId; }
    public void setCategoryId(Long categoryId) { this.categoryId = categoryId; }
    public String getCategoryName() { return categoryName; }
    public void setCategoryName(String categoryName) { this.categoryName = categoryName; }
    public Long getCount() { return count; }
    public void setCount(Long count) { this.count = count; }
}
