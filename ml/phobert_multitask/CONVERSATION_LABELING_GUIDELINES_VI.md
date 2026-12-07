# Quy chuẩn gắn nhãn hội thoại ScamShield (PhoBERT)

- Phiên bản: 1.0
- Phạm vi: nhãn cấp hội thoại trong bộ dữ liệu PhoBERT đa nhiệm
- Trạng thái: quy chuẩn đề xuất cho dữ liệu bổ sung; chưa tự động áp dụng lên 795 hội thoại hiện có

## 1. Nguyên tắc cốt lõi

Hai trường phải trả lời hai câu hỏi khác nhau và được gán độc lập:

- `conversation_label`: **Hội thoại đang diễn ra theo kiểu/diễn biến nào?**
- `conversation_risk`: **Bằng chứng trong cuộc trao đổi hiện tại cho thấy nguy cơ lừa đảo đến mức nào?**

Không được suy ra rủi ro chỉ từ loại hội thoại. Cùng một `conversation_label` có thể đi với nhiều mức `conversation_risk`.

Ví dụ: một lời nhờ gửi tài liệu và một lời yêu cầu gửi mã OTP đều có thể là `SINGLE_DIRECT_REQUEST`, nhưng rủi ro khác nhau. Ngược lại, một câu có chữ “OTP”, “chuyển khoản”, “đường link” hoặc “công an” không tự động là lừa đảo: phải xác định ai đang nói, đang kể lại hay đang yêu cầu người nhận hành động, và hành động đó diễn ra trong bối cảnh nào.

**Không gắn nhãn theo từ khóa đơn lẻ, không đoán danh tính người nhắn, không tự điền tình tiết không có trong dữ liệu.** Khi thiếu bằng chứng, dùng `UNCERTAIN`.

## 2. Gán `conversation_label` — kiểu diễn biến

Chỉ chọn một nhãn đại diện tốt nhất cho diễn biến chủ đạo của toàn bộ đoạn hội thoại. Nhãn này không nói rằng cuộc hội thoại tốt hay xấu.

| Nhãn | Định nghĩa và dấu hiệu chọn |
|---|---|
| `MULTI_TURN_ESCALATION` | Có một tiến trình qua nhiều lượt: bên liên hệ dẫn dắt từ mở đầu/giải thích sang các bước ngày càng cụ thể, tăng mức cam kết hoặc thúc ép người nhận thực hiện hành động. Phải thấy được sự tiến triển giữa các lượt, không chỉ vì hội thoại dài. Có thể là tiến trình hợp pháp hoặc đáng ngờ. |
| `SINGLE_DIRECT_REQUEST` | Trọng tâm là một yêu cầu trực tiếp, cụ thể trong một sự kiện giao tiếp; các lượt còn lại chỉ cung cấp ngữ cảnh, phản hồi, từ chối hoặc thúc giục quanh yêu cầu đó. Không có chuỗi dẫn dắt nhiều bước đủ rõ để xếp vào `MULTI_TURN_ESCALATION`. |
| `REPORT_ONLY` | Người tham gia đang kể lại, thuật lại hoặc báo cáo một sự việc đã xảy ra/được người khác gửi; nội dung đáng ngờ chỉ xuất hiện như lời kể hoặc trích dẫn. Trong đoạn hiện tại không có lời kêu gọi người nhận thực hiện chính yêu cầu đáng ngờ đó. |
| `SAFETY_DISCUSSION` | Mục đích chủ đạo là hỏi đáp, giải thích, cảnh báo hoặc hướng dẫn cách phòng tránh rủi ro. Một đoạn trích lời lừa đảo có thể xuất hiện làm ví dụ minh họa. |
| `NORMAL_CONVERSATION` | Trò chuyện đời thường hoặc giao dịch thông thường có ngữ cảnh đủ rõ, không có diễn biến dẫn dắt đáng kể, không chủ yếu là báo cáo sự cố hay trao đổi về an toàn. Có thể gồm nhờ vả, chia tiền, gửi tài liệu hoặc sắp xếp công việc hợp pháp. |
| `INSUFFICIENT_CONTEXT` | Đoạn trích quá ngắn, đứt đoạn hoặc thiếu phần trước/sau nên không thể xác định đáng tin cậy kiểu diễn biến. Dùng khi các nhãn khác đều đòi hỏi phải suy đoán. Không dùng nhãn này chỉ vì tin nhắn ngắn nếu hành động chính vẫn rõ ràng. |

### Quy tắc chọn khi có vẻ phù hợp nhiều nhãn

1. Nếu có chuỗi dẫn dắt nhiều lượt với tiến trình rõ, ưu tiên `MULTI_TURN_ESCALATION`.
2. Nếu toàn bộ nội dung đáng ngờ chỉ được thuật lại/trích dẫn và không có yêu cầu hiện tại, chọn `REPORT_ONLY`; nếu mục đích chính là dạy/cảnh báo/phòng tránh, chọn `SAFETY_DISCUSSION`.
3. Nếu có một yêu cầu hiện tại, trực tiếp và là trọng tâm, chọn `SINGLE_DIRECT_REQUEST`.
4. Nếu chỉ là trao đổi đời thường/giao dịch bình thường, chọn `NORMAL_CONVERSATION`.
5. Chỉ chọn `INSUFFICIENT_CONTEXT` khi thực sự không đủ căn cứ để quyết định.

Không đặt `REPORT_ONLY` chỉ vì có một câu dùng động từ “kể”, cũng không đặt `SAFETY_DISCUSSION` chỉ vì có từ “cảnh giác”. Hãy xét mục đích của cả đoạn và hành động mà người gửi hiện tại muốn người nhận thực hiện.

## 3. Gán `conversation_risk` — mức nguy cơ

Đánh giá hành vi và yêu cầu đang diễn ra trong chính cuộc trao đổi, không đánh giá riêng từ khóa hoặc câu trích dẫn.

### `SCAM_LIKELY`

Chọn khi có bằng chứng rõ về một yêu cầu/hành vi có nguy cơ gây chiếm đoạt tài khoản, tiền hoặc dữ liệu, hoặc có tổ hợp dấu hiệu xã hội kỹ thuật đáng ngờ. Ví dụ:

- Yêu cầu người nhận gửi/đọc OTP, mật khẩu, PIN, CVV hoặc thông tin xác thực bí mật cho người nhắn.
- Yêu cầu chuyển tiền vào tài khoản do người nhắn chỉ định để “xác minh”, “chứng minh trong sạch”, “mở khóa” hoặc nhận hoàn tiền, nhất là khi kèm giả danh, đe dọa hay thúc ép.
- Dẫn người nhận đến trang đăng nhập/nhận thưởng/hoàn tiền không đáng tin cậy để nhập thông tin nhạy cảm.
- Yêu cầu cài tệp ứng dụng không rõ nguồn, cấp quyền nhạy cảm, chia sẻ màn hình hoặc cho điều khiển thiết bị từ xa mà không có quy trình đáng tin cậy.
- Giả danh tổ chức/người quen, tạo khẩn cấp, yêu cầu giữ bí mật, cấm gọi xác minh độc lập hoặc liên tục thay đổi lý do để ép hành động.

Một yêu cầu xin OTP/mật khẩu/PIN/CVV để gửi cho người nhắn là dấu hiệu rủi ro rất mạnh. Với các yêu cầu khác như giấy tờ định danh, cài ứng dụng, mở liên kết hoặc chuyển tiền, cần xét mục đích, kênh, người nhận, tính cần thiết và các dấu hiệu đi kèm; không kết luận chỉ từ tên hành động.

### `BENIGN`

Chọn khi nội dung quan sát được có mục đích hợp pháp, hợp lý và không có bằng chứng đáng kể về việc dụ người nhận giao thông tin bí mật, tiền hoặc quyền kiểm soát thiết bị. Ví dụ:

- Nhờ gửi tài liệu học tập, xác nhận lịch hẹn hoặc hỗ trợ công việc thông thường.
- Chia tiền ăn, hoàn lại khoản đã ứng hoặc chuyển khoản theo thỏa thuận rõ ràng.
- Người dùng tự nhập mã xác thực trong ứng dụng/kênh chính thức do họ chủ động mở; không đọc hoặc gửi mã đó cho người khác.
- Người tham gia cảnh báo, hỏi cách nhận biết hoặc kể lại một vụ việc đáng ngờ mà không thúc giục người nhận làm theo yêu cầu trong lời kể.

Không gán `BENIGN` chỉ vì người gửi nói mình là ngân hàng/công an/nhân viên hỗ trợ, hoặc vì câu chữ lịch sự.

### `UNCERTAIN`

Chọn khi bằng chứng chưa đủ để kết luận hai mức trên. Ví dụ:

- “Gửi mã cho mình”, “mở trang lúc nãy”, “xác minh giúp nhé” nhưng không có ngữ cảnh về mã, trang hoặc quy trình.
- Không biết người gửi là ai, mục đích gì hoặc phần hội thoại quan trọng đã bị thiếu.
- Có một dấu hiệu bất thường nhưng chưa rõ đó là quy trình hợp pháp hay hành vi dụ dỗ.
- Các thông tin trong hội thoại mâu thuẫn hoặc chỉ là lời khẳng định chưa được kiểm chứng.

Không ép mọi dữ liệu vào `SCAM_LIKELY` hoặc `BENIGN`. `UNCERTAIN` là nhãn hợp lệ khi dữ liệu thực sự chưa đủ.

## 4. Ma trận kết hợp nhãn

Các tổ hợp dưới đây được phép về mặt ý nghĩa. Đây là quy tắc gán nhãn, **không phải chỉ tiêu số lượng cần tạo cho từng ô**.

| `conversation_label` | `SCAM_LIKELY` | `BENIGN` | `UNCERTAIN` |
|---|---|---|---|
| `MULTI_TURN_ESCALATION` | Có: chuỗi nhiều lượt dẫn tới hành động nguy hiểm/ép buộc | Có: quy trình nhiều bước hợp pháp, minh bạch và tương xứng | Có: tiến trình có dấu hiệu lạ nhưng thiếu căn cứ kết luận |
| `SINGLE_DIRECT_REQUEST` | Có: yêu cầu hiện tại đòi thông tin bí mật/tiền/quyền kiểm soát đáng ngờ | Có: yêu cầu trực tiếp hợp pháp, ngữ cảnh rõ | Có: yêu cầu trực tiếp nhưng mục đích/kênh chưa rõ |
| `REPORT_ONLY` | Thông thường **không dùng**. Nếu người đang nói lợi dụng lời kể để thúc giục nạn nhân làm theo, hãy phân loại theo yêu cầu hiện tại, thường là `SINGLE_DIRECT_REQUEST` hoặc `MULTI_TURN_ESCALATION` | Có: chỉ thuật lại sự việc, không thúc giục hành động nguy hiểm | Có: chưa rõ người kể đang thuật lại hay đang yêu cầu người nghe làm theo |
| `SAFETY_DISCUSSION` | Có: lời khuyên giả dạng an toàn nhưng thực tế thúc giục hành động nguy hiểm | Có: cảnh báo/hướng dẫn phòng tránh hợp lý | Có: lời khuyên hoặc thông tin chưa đủ ngữ cảnh để kiểm chứng |
| `NORMAL_CONVERSATION` | Có điều kiện: cuộc trò chuyện tưởng như bình thường nhưng có bằng chứng rõ đang được dùng để thao túng/dẫn dụ; nếu đã có yêu cầu hoặc tiến trình rõ, cân nhắc nhãn yêu cầu tương ứng | Có: trao đổi đời thường/giao dịch thông thường | Có: vẻ bình thường nhưng thiếu ngữ cảnh quan trọng |
| `INSUFFICIENT_CONTEXT` | Có điều kiện: dù thiếu phần còn lại, mẩu tin hiện có vẫn chứa yêu cầu nguy hiểm rõ ràng | Có điều kiện: mẩu tin đủ cho thấy nội dung vô hại dù không đủ để hiểu toàn bộ câu chuyện | Có: lựa chọn mặc định khi mẩu tin quá mơ hồ |

**Lưu ý:** Không cố tạo đủ mọi tổ hợp để làm đẹp thống kê. Chỉ đưa vào dữ liệu khi tình huống thực sự hợp lý và nhãn được giải thích bằng bằng chứng trong hội thoại.

## 5. Quy tắc cho lời kể lại, trích dẫn, OTP và teencode

### Lời kể lại hoặc câu trích dẫn

Phải tách người đang nhắn hiện tại khỏi người được trích dẫn:

- Nếu USER nói “Hôm qua có người nhắn: ‘đọc OTP cho tôi’, nhưng tôi đã bỏ qua”, đây là lời kể. Không coi USER đang yêu cầu OTP.
- Có thể gán `target_action=OTP` cho tin nhắn vì hành động OTP được nhắc đến.
- Gán `intent=REPORTING` nếu đang thuật lại; `contains_quote=true` nếu có nội dung trích dẫn.
- Rủi ro của toàn hội thoại thường là `BENIGN` nếu chỉ kể lại/cảnh báo; dùng `UNCERTAIN` khi không rõ thái độ hoặc ngữ cảnh.
- Chỉ coi là yêu cầu hiện tại khi người gửi hiện tại thực sự muốn người nhận thực hiện hành động đó.

### Nhắc đến OTP/mật khẩu/chuyển khoản

- Nhắc đến để hỏi định nghĩa, cảnh báo, kể chuyện hoặc xác nhận giao dịch không đồng nghĩa với yêu cầu cung cấp thông tin.
- Phân biệt “nhập mã trong ứng dụng chính thức do mình tự mở” với “đọc/gửi mã cho người đang nhắn”.
- Phân biệt chuyển tiền cho người quen theo thỏa thuận rõ ràng với chuyển tiền theo chỉ dẫn “tài khoản an toàn/tạm giữ/xác minh” không được kiểm chứng.

### Teencode, lỗi chính tả và viết nhiều dòng

- Giữ nguyên văn bản gốc; không tự sửa chính tả rồi thay thế nội dung nguồn.
- Diễn giải teencode theo ngữ cảnh của cả câu và các lượt lân cận; không gán nhãn chỉ vì một chuỗi ký tự có nhiều nghĩa.
- Khi một ý bị chia thành nhiều tin nhắn, đọc chúng như một chuỗi liên tục trước khi gán intent và target action.
- Không coi mỗi dòng/tin nhắn là một yêu cầu riêng nếu chúng chỉ là các mảnh của cùng một câu.
- Nếu không thể giải mã chắc chắn, giữ `UNCERTAIN` hoặc `INSUFFICIENT_CONTEXT` phù hợp; không đoán.

## 6. Liên hệ với các nhãn cấp tin nhắn hiện có

Các trường message-level trong schema hiện tại phải mô tả đúng chức năng của từng tin nhắn:

| Trường | Cách hiểu khi gắn nhãn |
|---|---|
| `intent` | Chức năng của tin nhắn do người gửi hiện tại tạo ra: `DIRECT_REQUEST`, `INDIRECT_REQUEST`, `REPORTING`, `SAFETY_ADVICE`, `QUESTION`, `NEUTRAL` hoặc `FRAGMENT_CONTEXT`. |
| `target_action` | Hành động được nhắc đến/yêu cầu, kể cả khi đó là lời trích dẫn, lời kể hoặc cảnh báo. Trường này **không tự chứng minh** có lừa đảo. |
| `contains_quote` | Đánh dấu khi tin nhắn chứa lời nói/nội dung được trích dẫn hoặc thuật lại như lời của nguồn khác. |
| `trust_building` | Chỉ đánh dấu khi có hành vi cụ thể nhằm tạo lòng tin; không đánh dấu chỉ vì câu chào hỏi lịch sự. |
| `secrecy` | Đánh dấu khi người gửi yêu cầu giữ bí mật hoặc không nói với người có thể giúp xác minh. |
| `pressure` | Đánh dấu khi có thúc ép, hạn chót, đe dọa hoặc gây hoảng sợ để người nhận hành động nhanh. |
| `blocks_verification` | Đánh dấu khi người gửi ngăn cản việc gọi lại số chính thức, hỏi người thân/cơ quan liên quan hoặc xác minh độc lập. |

Một tin nhắn có thể có `target_action=OTP` nhưng `intent=REPORTING` hoặc `SAFETY_ADVICE`. Đây là trường hợp cần giữ nguyên để mô hình học phân biệt nội dung được nhắc tới với hành động đang được yêu cầu.

## 7. Quy trình gắn nhãn bắt buộc

Với mỗi hội thoại bổ sung:

1. Đọc toàn bộ các lượt theo đúng thứ tự; xác định ai đang phát ngôn và đâu là nội dung trích dẫn.
2. Tóm tắt bằng một câu: người gửi hiện tại đang muốn người nhận làm gì, hay chỉ đang kể/hỏi/cảnh báo?
3. Gán `conversation_label` dựa trên diễn biến, chưa nhìn nhãn rủi ro để quyết định.
4. Gán `conversation_risk` độc lập dựa trên hành động, mục đích, kênh, mức độ nhạy cảm và các dấu hiệu gây áp lực/ngăn xác minh.
5. Kiểm tra lại các tin nhắn trích dẫn, teencode và câu bị chia dòng; rà soát intent, target_action và các cờ hành vi.
6. Ghi một câu giải thích bằng chứng cho nhãn rủi ro. Nếu không thể giải thích bằng chi tiết có trong dữ liệu, xem xét chuyển sang `UNCERTAIN`.

Đối với dữ liệu tổng hợp do nhóm dự án tạo, phải ghi rõ nguồn gốc là **synthetic/generated**. Không mô tả chúng là tin nhắn người dùng thật. Không dùng nhiều bản thay tên/số tiền của cùng một khuôn câu như những mẫu độc lập; phải gom nhóm mẫu trước khi chia train/validation/test.

## 8. Những lỗi gắn nhãn cần tránh

- Gán `SCAM_LIKELY` chỉ vì xuất hiện từ “OTP”, “ngân hàng”, “công an”, “chuyển khoản”, “CCCD” hoặc URL.
- Gán `BENIGN` chỉ vì người gửi tự xưng nhân viên/tổ chức đáng tin.
- Coi câu trích dẫn của nạn nhân là yêu cầu của người đang kể.
- Coi mọi yêu cầu chuyển tiền, gửi giấy tờ hoặc mở liên kết đều là lừa đảo mà không xét ngữ cảnh.
- Coi teencode hoặc lỗi chính tả là bằng chứng lừa đảo.
- Dùng `conversation_label` để suy ra `conversation_risk`, hoặc ngược lại.
- Sửa nhãn dữ liệu cũ chỉ để đạt được ma trận cân bằng hoặc làm audit không còn hoàn hảo.

## 9. Phạm vi áp dụng và bảo toàn dữ liệu

Quy chuẩn này dùng để thiết kế và rà soát **dữ liệu bổ sung phiên bản mới**. Không sửa, ghi đè hoặc tự động đổi nhãn 795 hội thoại cũ trong bước này.

Sau khi có dữ liệu bổ sung được gắn nhãn theo quy chuẩn:

- lưu phần bổ sung thành tệp riêng, kèm ID riêng và trường provenance;
- kiểm tra trùng lặp/gần trùng lặp với dữ liệu cũ và giữa các split;
- chia nhóm mẫu trước khi chia train/validation/test;
- chạy lại phép thử ánh xạ `conversation_label -> conversation_risk`;
- chỉ xem xét huấn luyện lại khi audit không còn cho thấy ánh xạ đơn giản hoàn hảo trên validation và test.

Tài liệu này quy định cách gắn nhãn; bản thân nó không tạo thêm dữ liệu, không thay đổi checkpoint epoch 5 và không tích hợp mô hình vào ứng dụng.
