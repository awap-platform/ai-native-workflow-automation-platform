import { apiBase, authFetch, authPost, authDelete } from "./client";
import type {
  DocumentVersionDto,
  CreateDocumentResponseDto,
  MultipartPartUrlDto,
  MultipartInitiatedDto,
  MultipartUploadStatusDto,
  MultipartCompletedDto,
  ScanRetryResponseDto,
} from "./types";
/** Absolute URL of the tenant-scoped document scan SSE stream. */
export function documentScanEventsUrl(fileId?: string): string {
  const query = fileId ? `?fileId=${encodeURIComponent(fileId)}` : "";
  return `${apiBase()}/api/v1/documents/events${query}`;
}

export function listDocuments(): Promise<DocumentVersionDto[]> {
  return authFetch<DocumentVersionDto[]>("/api/v1/documents");
}

export function createDocumentUpload(
  name: string,
  contentType: string,
  size: number,
): Promise<CreateDocumentResponseDto> {
  return authPost<CreateDocumentResponseDto>("/api/v1/documents", {
    name,
    contentType,
    size,
  });
}

export function getDocumentDownloadUrl(fileId: string): Promise<{ downloadUrl: string }> {
  return authFetch<{ downloadUrl: string }>(`/api/v1/documents/${fileId}/download`);
}

/** Starts a resumable upload and receives the part plan plus one presigned URL per part. */
export function initiateMultipartUpload(
  name: string,
  contentType: string,
  size: number,
  sha256: string,
): Promise<MultipartInitiatedDto> {
  return authPost<MultipartInitiatedDto>("/api/v1/documents/multipart", {
    name,
    contentType,
    size,
    sha256,
  });
}

/** Resume view: which parts are already durable. */
export function fetchMultipartUploadStatus(uploadId: string): Promise<MultipartUploadStatusDto> {
  return authFetch<MultipartUploadStatusDto>(
    `/api/v1/documents/multipart/${encodeURIComponent(uploadId)}`,
  );
}

/** Fresh presigned slot for one part, used when the original URL expired. */
export function presignMultipartPart(
  uploadId: string,
  partNumber: number,
): Promise<MultipartPartUrlDto> {
  return authPost<MultipartPartUrlDto>(
    `/api/v1/documents/multipart/${encodeURIComponent(uploadId)}/parts/${partNumber}/url`,
    {},
  );
}

export function acknowledgeMultipartPart(
  uploadId: string,
  partNumber: number,
): Promise<MultipartUploadStatusDto> {
  return authPost<MultipartUploadStatusDto>(
    `/api/v1/documents/multipart/${encodeURIComponent(uploadId)}/parts/${partNumber}`,
    {},
  );
}

/** Assembles the parts after the server verified every acked byte count. */
export function completeMultipartUpload(
  uploadId: string,
  sha256: string,
): Promise<MultipartCompletedDto> {
  return authPost<MultipartCompletedDto>(
    `/api/v1/documents/multipart/${encodeURIComponent(uploadId)}/complete`,
    { sha256 },
  );
}

export function abortMultipartUpload(uploadId: string): Promise<void> {
  return authDelete<void>(`/api/v1/documents/multipart/${encodeURIComponent(uploadId)}`);
}

/** Version history of one document, oldest first. */
export function listDocumentVersions(fileId: string): Promise<DocumentVersionDto[]> {
  return authFetch<DocumentVersionDto[]>(
    `/api/v1/documents/${encodeURIComponent(fileId)}/versions`,
  );
}

export function archiveDocumentVersion(versionId: string): Promise<DocumentVersionDto> {
  return authPost<DocumentVersionDto>(`/api/v1/documents/versions/${versionId}/archive`, {});
}

/** Soft-deletes a version. Used to clean up a pending slot after an interrupted upload. */
export function deleteDocumentVersion(versionId: string): Promise<DocumentVersionDto> {
  return authDelete<DocumentVersionDto>(
    `/api/v1/documents/versions/${encodeURIComponent(versionId)}`,
  );
}

/** Re-queues a SCAN_FAILED file; any other scan state answers 409. */
export function retryDocumentScan(fileId: string): Promise<ScanRetryResponseDto> {
  return authPost<ScanRetryResponseDto>(
    `/api/v1/documents/${encodeURIComponent(fileId)}/retry-scan`,
    {},
  );
}
