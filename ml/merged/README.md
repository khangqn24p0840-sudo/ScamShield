# ScamShield — expanded binary SMS dataset and evaluation

The model continues to use ScamShield's 4,096-dimensional hashed unigram/bigram Logistic Regression feature pipeline. These CSVs expand the training data and add an independent external test and controlled robustness tests.

## Dataset files

- \`train_binary_before_source_addition.csv\`: original 1,693 training rows retained for before/after comparison.
- \`supplemental_source_train.csv\`: new sanitized training examples from the source repository's official \`train.csv\`.
- \`train_binary.csv\`: combined training set.
- \`validation_binary.csv\`: validation only; threshold selection uses this file.
- \`test_binary.csv\`: original clean test, unchanged.
- \`test_adversarial_binary.csv\`: original adversarial test, unchanged.
- \`external_test_binary.csv\`: filtered, non-overlapping subset of the source repository's official \`test.csv\`. It is held out from training.
- \`external_robustness_variants.csv\`: four controlled text variants for every row in the external test.
- \`supplemental_source_report.md\`: source attribution, filtering, counts and leakage/privacy audit.
- \`train_merged.py\`: before/after training, validation-only threshold selection, error analysis and export.

All CSVs use \`content,label,source,source_category\`; the robustness CSV also has \`base_id,variant_type\`. Label 0 is legitimate/normal and label 1 is spam/suspected scam, following the datasets' source labels.

## Data source

The additional examples come from:

- Repository: \`trannguyenthaituan251209/vietnamese_sms_dataset\`
- Training source: \`train.csv\`
- External independent evaluation source: \`test.csv\`
- License stated in its README: CC BY 4.0

The linked \`test.csv\` was not used for training because its source README explicitly designates it as an independent test split. Instead, the accompanying \`train.csv\` supplies supplemental training rows and a deduplicated part of \`test.csv\` is retained as a separate external evaluation set. See \`supplemental_source_report.md\` for attribution and filtering details.

## Train and evaluate

Run from the ScamShield repository root:

\`\`\`powershell
python ml\\merged\\train_merged.py
\`\`\`

The script:
1. Trains an original model on the preserved 1,693-row training set.
2. Trains an expanded model on the combined training set.
3. Selects the expanded model's threshold on validation only, maximizing F1 while requiring recall of at least 90% by default.
4. Compares both models at threshold 0.50 and evaluates the expanded model at the selected threshold.
5. Evaluates clean, adversarial, external and synthetic robustness sets. Clean/adversarial rows are paired held-out cases: their labels and source categories must match row-by-row, while both remain disjoint from train/validation.
6. Validates each robustness variant against its `base_id`; accentless is expected to preserve normalized features. A lexical-substitution variant may be omitted when no safe synonym exists.
6. Writes \`evaluation_results.json\`, \`error_analysis.csv\` and \`false_negatives.csv\`.

To change the validation recall constraint:

\`\`\`powershell
python ml\\merged\\train_merged.py --min-validation-recall 0.95
\`\`\`

The test, external-test and robustness sets must never be used for threshold selection or model fitting. Synthetic robustness results should be reported separately from the clean external test. The robustness categories are checked by content, not just by row count. The lexical-substitution set may contain fewer rows because the generator does not invent synonyms for text that has no safe substitution.

## Error analysis

- \`error_analysis.csv\` contains predictions from both the original and expanded models for each test row.
- \`false_negatives.csv\` contains the expanded model's missed positive samples at the selected threshold, including the probability and lexical signal tags.

Use these files to inspect why messages were missed instead of inferring causes from aggregate metrics alone.

## Export for Android

After reviewing the evaluation results:

\`\`\`powershell
python ml\\merged\\train_merged.py --export-tflite
\`\`\`

This exports:
- \`app/src/main/assets/scam_text_merged.tflite\`
- \`app/src/main/assets/scam_text_merged_threshold.txt\`

The original \`scam_text.tflite\` is not overwritten. Android's updated \`TextModel.kt\` prefers the merged model and its validation-selected threshold, then falls back to the previous model if the merged model is absent or invalid.

TensorFlow is needed only for \`--export-tflite\`. The evaluation script needs the project's pandas, NumPy and scikit-learn dependencies.


## Ghi chú kiểm thử đã chạy (06/12/2026)

- Clean test và adversarial test là các phiên bản được ghép cặp của cùng ca kiểm thử; nội dung trùng giữa hai tập là điều có thể xảy ra và không tự động là rò rỉ. Script kiểm tra số dòng, nhãn và source_category khớp theo từng cặp, đồng thời vẫn yêu cầu cả hai tập tách biệt khỏi train/validation/external test.
- Expanded binary model trên external test 227 mẫu ở threshold 0.50: accuracy **91,19%**, precision **90,00%**, recall **50,00%**, FPR **1,05%** (TP=18, FN=18, FP=2, TN=189). Nhãn positive của nguồn là spam/scam gộp và có cả promotion_spam/uncertain_spam; không diễn giải đây là scam-only recall.
- Kết quả này cho thấy external recall còn thấp; model chưa sẵn sàng triển khai. Hãy đọc error_analysis.csv và false_negatives.csv trước khi quyết định thay đổi dữ liệu hoặc threshold.
