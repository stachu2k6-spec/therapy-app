import { Component } from '@angular/core';
import { RouterModule } from '@angular/router';
import { MenuItem } from 'primeng/api';
import { AppMenuitem } from './app.menuitem';

@Component({
    selector: 'app-menu',
    standalone: true,
    imports: [AppMenuitem, RouterModule],
    template: `<ul class="layout-menu">
        @for (item of model; track item; let i = $index) {
            @if (!item.separator) {
                <li app-menuitem [item]="item" [index]="i" [root]="true"></li>
            }
            @if (item.separator) {
                <li class="menu-separator"></li>
            }
        }
    </ul>`
})
export class AppMenu {
    model: MenuItem[] = [];

    ngOnInit() {
        this.model = [
            {
                label: 'Home',
                items: [{ label: 'Home', icon: 'pi pi-fw pi-home', routerLink: ['/'] }]
            },


            {
                label: 'Menu',
                items: [
                    { label: 'Patients', icon: 'pi pi-fw pi-user', routerLink: ['/menu/patients'] },
                    { label: 'Meetings', icon: 'pi pi-fw pi-calendar', routerLink: ['/menu/meetings'] },
                    { label: 'Symptoms', icon: 'pi pi-fw pi-exclamation-circle', routerLink: ['/menu/symptoms'] },
                    { label: 'Exercises', icon: 'pi pi-fw pi-comment', routerLink: ['/menu/exercises'] },
                ]
            }
        ];
    }
}
