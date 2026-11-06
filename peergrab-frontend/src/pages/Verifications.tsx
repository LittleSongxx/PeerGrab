import { useState } from 'react';
import { useMyVerificationQuery } from '../api/queries';
import { useSubmitVerificationMutation, useUploadMutation } from '../api/mutations';
import { useAuth } from '../auth/AuthProvider';
import { showToast } from '../utils/toast';
import LoadingSkeleton from '../components/LoadingSkeleton';
import UiIcon from '../components/UiIcon';

const STATUS_TEXT = {
  PENDING: { label: '审核中', className: 'tag amber', hint: '材料已提交，平台会在 1 个工作日内审核。' },
  APPROVED: { label: '已认证', className: 'tag green', hint: '学生身份已认证，可正常参与交易与评价。' },
  REJECTED: { label: '未通过', className: 'tag red', hint: '材料未通过审核，请根据原因补充后重新提交。' },
} as const;

/** 学生认证页：上传学籍材料 → 提交审核 → 展示审核状态；被驳回可重新提交。 */
export default function Verifications() {
  const { profile } = useAuth();
  const verificationQuery = useMyVerificationQuery();
  const uploadMutation = useUploadMutation();
  const submitMutation = useSubmitVerificationMutation();

  const [studentNo, setStudentNo] = useState('');
  const [realName, setRealName] = useState('');
  const [college, setCollege] = useState('');
  const [evidenceUrl, setEvidenceUrl] = useState<string | null>(null);
  const [evidenceName, setEvidenceName] = useState<string | null>(null);

  const verification = verificationQuery.data ?? null;
  const canSubmit = !verification || verification.status === 'REJECTED';

  const upload = async (file: File) => {
    try {
      const uploaded = await uploadMutation.mutateAsync(file);
      setEvidenceUrl(uploaded.url);
      setEvidenceName(uploaded.fileName);
      showToast('success', '材料已上传，提交认证即可进入审核。');
    } catch (error) {
      showToast('error', error instanceof Error ? error.message : '上传失败');
    }
  };

  const submit = async () => {
    if (!studentNo.trim() || !realName.trim() || !college.trim()) {
      showToast('error', '请填写学号、姓名与院系');
      return;
    }
    try {
      await submitMutation.mutateAsync({
        studentNo: studentNo.trim(),
        realName: realName.trim(),
        college: college.trim(),
        campusId: profile?.campusId ?? 1,
        evidenceUrl,
      });
      showToast('success', '认证材料已提交，等待审核。');
    } catch (error) {
      showToast('error', error instanceof Error ? error.message : '提交失败');
    }
  };

  return (
    <div className="page-stack verifications-page" data-testid="verification-page">
      <header className="page-intro">
        <div>
          <span className="page-eyebrow">STUDENT VERIFICATION</span>
          <h1>学生认证</h1>
          <p>认证后账号会展示校园身份，提升交易信任度；材料仅用于平台审核。</p>
        </div>
        <span className="tag blue"><UiIcon name="shield" size={14} /> 校园身份核验</span>
      </header>

      {verificationQuery.isLoading ? (
        <LoadingSkeleton variant="panel" rows={1} label="正在加载认证状态…" />
      ) : (
        <div className="verification-grid">
          <section className="section-card verification-status" data-testid="verification-status">
            <div className="section-heading">
              <div><span className="section-kicker">当前状态</span><h2>认证进度</h2></div>
              {verification && (
                <span className={STATUS_TEXT[verification.status].className}>
                  {STATUS_TEXT[verification.status].label}
                </span>
              )}
            </div>
            {verification ? (
              <>
                <p>{STATUS_TEXT[verification.status].hint}</p>
                <dl className="detail-facts__list">
                  <div><dt>学号</dt><dd>{verification.studentNo}</dd></div>
                  <div><dt>姓名</dt><dd>{verification.realName}</dd></div>
                  <div><dt>院系</dt><dd>{verification.college}</dd></div>
                  <div><dt>提交时间</dt><dd>{new Date(verification.submittedAt).toLocaleString('zh-CN')}</dd></div>
                  {verification.reason && <div><dt>审核意见</dt><dd>{verification.reason}</dd></div>}
                  {verification.evidenceUrl && (
                    <div><dt>证明材料</dt><dd><a href={verification.evidenceUrl} target="_blank" rel="noreferrer">查看</a></dd></div>
                  )}
                </dl>
              </>
            ) : (
              <p>尚未提交认证。完成认证后可获得「已认证」标识。</p>
            )}
          </section>

          {canSubmit && (
            <section className="section-card verification-form-card">
              <div className="section-heading">
                <div>
                  <span className="section-kicker">{verification ? '重新提交' : '提交认证'}</span>
                  <h2>填写学籍信息</h2>
                  <p>学号与姓名需与校园卡/学生证一致。</p>
                </div>
              </div>
              <form className="verification-form" data-testid="verification-form"
                onSubmit={(event) => { event.preventDefault(); void submit(); }}>
                <label htmlFor="verification-student-no">学号</label>
                <input id="verification-student-no" data-testid="verification-student-no"
                  value={studentNo} onChange={(event) => setStudentNo(event.target.value)} placeholder="例如 2024010101" />
                <label htmlFor="verification-real-name">姓名</label>
                <input id="verification-real-name" data-testid="verification-real-name"
                  value={realName} onChange={(event) => setRealName(event.target.value)} placeholder="与证件一致" />
                <label htmlFor="verification-college">院系</label>
                <input id="verification-college" data-testid="verification-college"
                  value={college} onChange={(event) => setCollege(event.target.value)} placeholder="例如 计算机学院" />
                <label className="btn btn-secondary upload-btn">
                  {uploadMutation.isPending ? '上传中…' : (evidenceName ?? '上传学生证/校园卡照片')}
                  <input type="file" accept="image/*,.pdf" hidden data-testid="verification-file"
                    onChange={(event) => {
                      const file = event.target.files?.[0];
                      if (file) void upload(file);
                    }} />
                </label>
                {evidenceUrl && <p className="muted">已上传：{evidenceName}</p>}
                <button type="submit" className="btn btn-primary" data-testid="verification-submit"
                  disabled={submitMutation.isPending}>
                  {submitMutation.isPending ? '提交中…' : '提交认证材料'}
                </button>
              </form>
            </section>
          )}
        </div>
      )}
    </div>
  );
}
