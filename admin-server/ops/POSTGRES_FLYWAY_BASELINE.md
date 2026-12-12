# PostgreSQL và Flyway của Central

Central chạy Flyway V1–V14 khi khởi động rồi để Hibernate kiểm schema. Luôn giữ `spring.flyway.baseline-on-migrate=false` và `spring.jpa.hibernate.ddl-auto=validate`. Cách chuẩn bị DB test nằm trong [hướng dẫn phát triển](../../docs/DEVELOPER_GUIDE.md#build-và-test-từ-repo-root).

## DB mới

Bộ cài Windows tạo PostgreSQL riêng và chạy V1–V14 trên DB rỗng. Các migration:

| Migration | Nội dung |
| --- | --- |
| V1–V2 | Bảng gốc, session Admin và health USBGuard |
| V3 | Workspace, enrollment theo slot, khóa ngoại ghép theo workspace |
| V4–V6 | Revoke obligation, cửa sổ quan sát, receipt thực thi và audit policy |
| V7, V10 | V7 là pilot theo dõi tệp đã bỏ. V10 xóa bảng và dữ liệu của V7. V7 vẫn nằm trong lịch sử để Flyway xác thực bản đã cài |
| V8 | Biên nhận thao tác policy theo `operationId` |
| V9 | `outcome` của thao tác Admin. Audit cũ nhận `SUCCEEDED` |
| V11 | Liên kết sự kiện `POLICY_REVOKE_APPLIED` do ACK tạo với obligation Revoke, kèm ràng buộc duy nhất |
| V12 | Backfill trạng thái USB gần nhất vào `usb_device_states` và thêm index cho trạng thái, tra cứu khi Allow và retention sau này. Lịch sử `usb_events` được giữ nguyên |
| V13 | Tạo hoạt động tệp và receipt chống trùng, thêm cờ theo dõi mặc định bật cùng trạng thái đã báo trên endpoint, mở rộng ràng buộc audit để lưu lần đổi cờ |
| V14 | Thêm cột đường dẫn cũ trên USB. Cột để trống với bản ghi có từ V13 |

## Nâng cấp DB đã có lên V14

Bộ cài Windows chỉ hỗ trợ cài mới. Nâng cấp DB cần kế hoạch bảo trì và rollback riêng:

1. Dừng mọi tiến trình Central đang ghi. Xác minh đúng DB và tạo bản sao lưu đã thử khôi phục.
2. Diễn tập trên bản sao cô lập. Kiểm lịch sử Flyway và số bản ghi workspace, endpoint, sự kiện và audit trước và sau.
3. V10 xóa dữ liệu pilot theo dõi tệp. V11 giữ sự kiện cũ và thêm liên kết có thể rỗng. V12 điền projection từ quan sát mới nhất của mỗi định danh USB trên từng endpoint. V13 tạo bảng hoạt động tệp rỗng và đặt cờ mặc định bật cho endpoint hiện có tại revision đang lưu. Đối chiếu trang thiết bị, tổng quan và cờ theo dõi của từng workspace sau nâng cấp.
4. Nếu Flyway báo dòng không hợp lệ, xử lý ràng buộc được báo rồi chạy lại. Không ép baseline.

[Quy trình bảo trì](../../docs/DEVELOPER_GUIDE.md#bảo-trì-và-chẩn-đoán)

## Lịch sử

Các mục dưới chỉ dùng khi gặp DB được tạo trước các migration tương ứng.

**V5 → V6.** V6 giữ dữ liệu hợp lệ và kiểm policy version, quan hệ Revoke và receipt thực thi khi migrate. Dùng writer hỗ trợ V6 để thay đổi policy và audit nằm trong cùng giao dịch. Audit tạo trước V6 không có tên tài khoản đã lưu.

**V3 → V4.** Sau khi chạy bản V4, chỉ dùng bản Central giữ whitelist và Revoke obligation cùng nhau. Writer trước V4 có thể bật HASH mà obligation vẫn còn, và Agent sẽ từ chối snapshot mâu thuẫn đó. Với báo cáo thực thi, triển khai Central hỗ trợ V5 trước Agent báo cáo. Khi rollback, chỉ dùng bản hỗ trợ V4, và bản hỗ trợ hợp đồng báo cáo V5 nếu fleet dựa vào kết quả thực thi. Bản rollback phải tiếp tục trả policy Revoke contract v1 cho Agent đã lưu contract đó.

**V1/V2 trên DB chưa có Flyway.** Chỉ áp dụng cho DB cũ được Hibernate `ddl-auto=update` tạo. V3 từ chối migrate schema V1/V2 đã có dữ liệu endpoint, thiết bị, sự kiện hoặc whitelist, nên cần quyết định ánh xạ workspace trước. Bước baseline cần JAR build từ commit `e8cb0bb804204990256184ef3281be862b73cd84`, commit cuối có migration dừng ở V2.

1. Dừng mọi Admin Server nối vào DB. Sao lưu cả cấu trúc và dữ liệu, xác minh bản sao khôi phục được.
2. Chạy truy vấn chỉ đọc trên DB ứng dụng:

   ```sql
   SELECT current_database() AS db, current_schema() AS schema,
     (SELECT COUNT(*) FROM information_schema.tables
       WHERE table_schema='public' AND table_type='BASE TABLE'
         AND table_name IN ('admin_users','endpoints','usb_devices','usb_events',
                            'endpoint_whitelist_entries')) AS expected_app_tables,
     (SELECT COUNT(*) FROM information_schema.tables
       WHERE table_schema='public' AND table_type='BASE TABLE') AS total_public_tables,
     to_regclass('public.flyway_schema_history') AS existing_flyway_history;
   ```

   Chỉ tiếp tục khi `db=usbshield`, `schema=public`, `expected_app_tables=5`, `total_public_tables=5` và `existing_flyway_history` là NULL. Khác đi thì dừng và rà schema, không ép baseline.
3. Đặt `USBSHIELD_DB_USERNAME`, `USBSHIELD_DB_PASSWORD`, `USBSHIELD_DB_HOST`, `USBSHIELD_DB_PORT` và `USBSHIELD_DB_NAME=usbshield` trong môi trường của tiến trình, không đưa vào tham số dòng lệnh hay Git. Chạy một lần từ thư mục repo của commit trên:

   ```powershell
   java -jar admin-server/target/usbshield-admin-server.jar `
     --spring.main.web-application-type=none `
     --spring.flyway.baseline-on-migrate=true `
     --spring.flyway.baseline-version=1 `
     --spring.jpa.hibernate.ddl-auto=validate
   ```

   Lệnh đánh dấu V1 là baseline, chạy V2 để thêm cột còn thiếu bằng `ADD COLUMN IF NOT EXISTS` và gán `credential_version` thiếu bằng 0, rồi để Hibernate kiểm schema. Không lưu `baseline-on-migrate=true` vào cấu hình. Có thể phải dừng tiến trình non-web sau khi log kết thúc.
4. Kiểm lịch sử bằng `SELECT installed_rank, version, description, type, success FROM public.flyway_schema_history ORDER BY installed_rank;`. Kết quả cần V1 `BASELINE` và V2 `SQL` thành công. Admin Server phải khởi động bình thường không cần baseline và giữ nguyên dữ liệu.
