<div class="hs-container hs-page-offset">
    <section class="hs-section" data-tab-container>
        <div class="hs-section-head">
            <h1 class="hs-section-title">Tủ Phim &amp; Lịch Sử Xem Đồng Bộ</h1>
            <button type="button" id="hs-library-sync-btn" class="hs-section-more" style="background: transparent; cursor: pointer;">
                ↻ Đồng bộ ngay
            </button>
        </div>
        <p id="hs-library-status" style="margin: 0 0 20px; color: var(--text-muted); font-size: 13px;">
            Dữ liệu tự động đồng bộ 2 chiều với ứng dụng HS Stream trên Android &amp; TV khi đăng nhập.
        </p>

        <div class="hs-tabs" data-tab-group>
            <button type="button" class="is-active" data-tab-target="lib-history">Xem tiếp <span id="hs-count-history"></span></button>
            <button type="button" data-tab-target="lib-favorites">Yêu thích <span id="hs-count-favorites"></span></button>
            <button type="button" data-tab-target="lib-bookmarks">Danh sách lưu <span id="hs-count-bookmarks"></span></button>
        </div>

        <div id="lib-history" class="hs-tab-pane is-active">
            <div id="hs-lib-history-grid" class="hs-grid"></div>
        </div>

        <div id="lib-favorites" class="hs-tab-pane">
            <div id="hs-lib-favorites-grid" class="hs-grid"></div>
        </div>

        <div id="lib-bookmarks" class="hs-tab-pane">
            <div id="hs-lib-bookmarks-grid" class="hs-grid"></div>
        </div>
    </section>
</div>
