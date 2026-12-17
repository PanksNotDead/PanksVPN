package job

import (
	"github.com/mhsanaei/3x-ui/v3/internal/logger"
	"github.com/mhsanaei/3x-ui/v3/internal/web/service"
)

// WdttSyncJob carries client renewals and removals over to the WDTT server.
type WdttSyncJob struct{ wdttService service.WdttService }

func NewWdttSyncJob() *WdttSyncJob { return new(WdttSyncJob) }

func (j *WdttSyncJob) Run() {
	if err := j.wdttService.Sync(); err != nil {
		logger.Warning("WDTT sync failed:", err)
	}
}
