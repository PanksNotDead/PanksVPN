package controller

import (
	"github.com/gin-gonic/gin"

	"github.com/mhsanaei/3x-ui/v3/internal/web/service"
)

// WdttController manages WDTT accesses and the list of the owner's other servers.
type WdttController struct {
	wdttService   service.WdttService
	mirrorService service.MirrorService
}

func NewWdttController(api *gin.RouterGroup) *WdttController {
	a := &WdttController{}
	g := api.Group("/wdtt")
	g.GET("/status", a.status)
	g.POST("/create", a.create)
	g.POST("/del", a.del)
	g.POST("/sync", a.sync)
	m := api.Group("/mirrors")
	m.GET("/list", a.mirrors)
	m.POST("/set", a.setMirrors)
	api.POST("/panks/inbounds", a.panksInbounds)
	return a
}

type wdttClientBody struct {
	Email string `json:"email" binding:"required"`
}

func (a *WdttController) status(c *gin.Context) {
	status, err := a.wdttService.Status()
	jsonObj(c, status, err)
}

func (a *WdttController) create(c *gin.Context) {
	var body wdttClientBody
	if err := c.ShouldBindJSON(&body); err != nil {
		jsonMsg(c, I18nWeb(c, "somethingWentWrong"), err)
		return
	}
	link, err := a.wdttService.Create(body.Email)
	if err == nil {
		notifyClientsChanged()
	}
	jsonObj(c, link, err)
}

func (a *WdttController) del(c *gin.Context) {
	var body wdttClientBody
	if err := c.ShouldBindJSON(&body); err != nil {
		jsonMsg(c, I18nWeb(c, "somethingWentWrong"), err)
		return
	}
	err := a.wdttService.Delete(body.Email)
	if err == nil {
		notifyClientsChanged()
	}
	jsonObj(c, "", err)
}

func (a *WdttController) sync(c *gin.Context) { jsonObj(c, "", a.wdttService.Sync()) }

func (a *WdttController) mirrors(c *gin.Context) { jsonObj(c, a.mirrorService.Get(), nil) }

func (a *WdttController) setMirrors(c *gin.Context) {
	var body struct {
		Mirrors []string `json:"mirrors"`
	}
	if err := c.ShouldBindJSON(&body); err != nil {
		jsonMsg(c, I18nWeb(c, "somethingWentWrong"), err)
		return
	}
	jsonObj(c, "", a.mirrorService.Set(body.Mirrors))
}

func (a *WdttController) panksInbounds(c *gin.Context) {
	var body struct {
		Remark   string `json:"remark" binding:"required"`
		ResetDay int    `json:"resetDay"`
	}
	if err := c.ShouldBindJSON(&body); err != nil {
		jsonMsg(c, I18nWeb(c, "somethingWentWrong"), err)
		return
	}
	n, err := service.PanksInbounds(body.Remark, body.ResetDay)
	jsonObj(c, n, err)
}
