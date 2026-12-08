# Firewall và HTTPS trên Central

Bộ cài R1 tự cấu hình các mục dưới đây. Dùng tài liệu này khi cần đối chiếu hoặc cấu hình tay.

- Backend Central dùng `127.0.0.1:18080`, PostgreSQL dùng `127.0.0.1:15432`. Không mở hai cổng này ra LAN.
- Điền IPv4 LAN tĩnh, CIDR Agent, tên DNS nội bộ và đường dẫn TLS vào [mẫu Nginx](../nginx/usbshield-https-acl.conf.example). Chứng chỉ server cần IP SAN `127.0.0.1` và DNS SAN của LAN. Chỉ service identity của proxy đọc được private key.
- Cho phép TCP/443 vào địa chỉ LAN từ các CIDR Agent đã cấp. Listener LAN chỉ chuyển tiếp đường dẫn Agent API đã chuẩn hóa. Listener loopback riêng phục vụ Admin và xác thực.
- URL HTTPS của Agent phải khớp DNS SAN của LAN. Agent nhận CA qua `USBSHIELD_TLS_CA_CERTIFICATE`. Desktop tin CA PEM trong cấu hình launcher và xác thực IP SAN loopback.
- Chạy [ACL verifier](../tests/verify-phase3-https-acl.sh) từ loopback của Central và từ một máy Agent thật. Lệnh và kết quả mong đợi nằm trong [hướng dẫn nghiệm thu](../../docs/LAB_ACCEPTANCE_GUIDE.md#kiểm-acl-và-tls).
