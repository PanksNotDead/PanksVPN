package service

import (
	"fmt"
	"strings"
	"unicode/utf8"

	"github.com/mhsanaei/3x-ui/v3/internal/database"
	"github.com/mhsanaei/3x-ui/v3/internal/database/model"
)

// PanksInbounds sets what the PanksVPN admin app manages on the server's VLESS
// inbounds: the name clients see and the day the traffic counters start over.
// Only these columns change, so clients and stream settings stay untouched.
func PanksInbounds(remark string, resetDay int) (int64, error) {
	remark = strings.TrimSpace(remark)
	if remark == "" || utf8.RuneCountInString(remark) > 64 {
		return 0, fmt.Errorf("remark must be 1-64 characters")
	}
	if resetDay < 0 || resetDay > 31 {
		return 0, fmt.Errorf("reset day must be 0-31")
	}
	reset := "never"
	day := 1
	if resetDay > 0 {
		reset, day = "monthly", resetDay
	}
	result := database.GetDB().Model(&model.Inbound{}).Where("protocol = ?", "vless").
		Updates(map[string]any{"remark": remark, "traffic_reset": reset, "traffic_reset_day": day})
	return result.RowsAffected, result.Error
}
